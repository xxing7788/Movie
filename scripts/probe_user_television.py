"""Bounded direct-only audit of the user's original Tivi.txt; no LAN/loopback probing."""
from pathlib import Path
import concurrent.futures, hashlib, ipaddress, json, socket, threading, time
import urllib.request, urllib.error
from urllib.parse import urlsplit, urljoin

ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/'android/build/cat-bridge-20261128/live-source'
LOCK=threading.Lock();HOSTS={};DNS={}

def public(url):
    u=urlsplit(url)
    if u.scheme not in ('http','https') or not u.hostname or u.username:return False
    host=u.hostname
    if host.lower() in ('localhost','localhost.localdomain'):return False
    with LOCK: addresses=DNS.get(host)
    if addresses is None:
        try: addresses=[item[4][0] for item in socket.getaddrinfo(host,u.port or (443 if u.scheme=='https' else 80),type=socket.SOCK_STREAM)]
        except OSError:return False
        with LOCK:DNS[host]=addresses
    return bool(addresses) and all(ipaddress.ip_address(a).is_global for a in addresses)

class Redirect(urllib.request.HTTPRedirectHandler):
    max_redirections=3
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        if not public(newurl):raise ValueError('redirect_not_public')
        return super().redirect_request(req,fp,code,msg,headers,newurl)

def fetch(url,limit):
    if not public(url):raise ValueError('non_public_or_unresolvable')
    host=urlsplit(url).hostname
    with LOCK: gate=HOSTS.setdefault(host,threading.BoundedSemaphore(2))
    with gate:
        opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),Redirect())
        request=urllib.request.Request(url,headers={'User-Agent':'okhttp/3.15','Range':f'bytes=0-{limit-1}'})
        with opener.open(request,timeout=4) as response:
            data=response.read(limit)
            return response.geturl(),data,response.status

def probe(row):
    name,url,group=row;result={'name':name,'group':group,'url_sha256':hashlib.sha256(url.encode()).hexdigest(),'route':'direct'}
    if urlsplit(url).hostname in ('127.0.0.1','localhost','::1'):
        result.update(status='requires_external_local_service',port=urlsplit(url).port);return result
    try:
        address,data,status=fetch(url,65536)
        for depth in range(3):
            text=data.decode('utf-8-sig',errors='replace')
            if not text.lstrip().startswith('#EXTM3U'):
                result['status']='not_hls';result['http_status']=status;return result
            entries=[line.strip() for line in text.splitlines() if line.strip() and not line.startswith('#')]
            if not entries:result['status']='empty_hls';return result
            if '#EXT-X-STREAM-INF' in text:
                address,data,status=fetch(urljoin(address,entries[0]),65536);continue
            segment,prefix,code=fetch(urljoin(address,entries[0]),1024)
            # fMP4 may begin at EXT-X-MAP rather than the first media fragment.
            transport=bool(prefix) and (prefix[0]==0x47 or any(x in prefix[:96] for x in (b'ftyp',b'moof',b'styp',b'mdat',b'ID3')))
            result.update(status='hls_media_prefix_verified' if transport else 'segment_unrecognized',playlist_http=status,segment_http=code,segment_bytes=len(prefix),decoded=False)
            return result
        result['status']='nested_playlist_limit'
    except urllib.error.HTTPError as error:result.update(status='http_error',http_status=error.code)
    except Exception as error:result.update(status='unavailable',error_type=type(error).__name__)
    return result

if __name__=='__main__':
    rows=[];group='';raw=(OUT/'Tivi.txt').read_text('utf-8-sig')
    for line in raw.splitlines():
        if ',' not in line:continue
        name,url=line.split(',',1)
        if '#genre#' in url:group=name;continue
        rows.append((name.strip(),url.strip(),group))
    if len(rows)>400:raise ValueError('bounded audit refuses more than 400 supplied URLs')
    start=time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool: results=list(pool.map(probe,rows))
    counts={}
    for row in results:counts[row['status']]=counts.get(row['status'],0)+1
    report={'route':'direct-only; process-local ProxyHandler({})','source_sha256':hashlib.sha256((OUT/'Tivi.txt').read_bytes()).hexdigest(),'elapsed_seconds':round(time.monotonic()-start,1),'counts':counts,'results':results,'television_tested':False,'decoder_tested':False}
    (OUT/'bounded-stream-audit.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),'utf-8')
    print(json.dumps({'counts':counts,'elapsed_seconds':report['elapsed_seconds']},ensure_ascii=False))
