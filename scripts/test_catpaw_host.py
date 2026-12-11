"""Exercise the real Node host with synthetic, locally owned subscription bundles."""
from pathlib import Path
import hashlib
import http.cookiejar
import json
import os
import shlex
import shutil
import subprocess
import tempfile
import time
import unittest
import urllib.request
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = r'''
const http = require('node:http');
exports.start = async () => {
  const initCounts = {}, initialized = {};
  let directHomeCalls = 0, biliCalls=0, biliAborted=0;
  const credentialPuts = {quark:0,uc:0,baidu:0}, credentialAttempts = {};
  const server = catServerFactory(async (req,res) => {
    const base = 'http://127.0.0.1:' + server.address().port;
    if (req.url === '/api/bili-stats') {
      res.end(JSON.stringify({calls:biliCalls,aborted:biliAborted}));return;
    }
    if (/^\/(?:spider\/pomo\/3\/)?stream(?:\.ts)?\?fixture=1$/.test(req.url)) {
      const bytes = Buffer.from([0x47, 0x00, 0xff, 0x2a]);
      if (req.method !== 'GET' && req.method !== 'HEAD') {res.end('fixture must not admit writes');return;}
      const rang = req.headers.range === 'bytes=1-3';
      res.writeHead(rang ? 206 : 200, {
        'Content-Type': 'video/mp2t',
        'Content-Length': rang ? 3 : 4,
        ...(rang ? {'Content-Range': 'bytes 1-3/4'} : {})
      });
      res.end(rang ? bytes.subarray(1) : bytes);return;
    }
    if (req.url.startsWith('/spider/biliys/3/proxy/mpd/0?')) {
      const play=JSON.parse(new URL(base+req.url).searchParams.get('id')||'{}');
      if(play.cid===100){res.setHeader('content-type','application/dash+xml');res.end('<MPD><Period/></MPD>');return;}
      res.writeHead(play.cid===112?403:500,{'content-type':'application/json'});
      res.end(JSON.stringify({statusCode:500,message:play.cid===102?'unrelated_error':'DASH数据为空'}));return;
    }
    if (req.url.startsWith('/spider/biliys/3/proxy/seg?url=')) {
      const raw=new URL(base+req.url).searchParams.get('url');
      const target=new URL(Buffer.from(raw,'base64url').toString('utf8'));
      if(target.hostname==='api.bilibili.com'){
        biliCalls++;const cid=Number(target.searchParams.get('cid'));
        if(req.headers.cookie||req.headers.authorization){res.writeHead(403);res.end('{}');return;}
        if(cid===109||cid===115){res.once('close',()=>{if(!res.writableFinished)biliAborted++;});await new Promise(resolve=>setTimeout(resolve,3200));if(res.destroyed)return;}
        res.setHeader('content-type','application/json');
        if(cid===108){res.end('x'.repeat(512*1024+1));return;}
        const urls={116:'https://unit.partner-cdn.net:4483/movie.mp4?test=owned',117:'https://unit.bilivideo.com:4483/movie.mp4',118:'http://10.0.0.1/website',119:'http://[::1]/website',120:'https://unit.partner-cdn.net:0/movie.mp4',121:'https://unit.partner-cdn.net/movie.mp4?q='+('x'.repeat(9000)),123:'http://metadata.google.internal/website',124:'https://8.8.8.8:4483/movie.mp4',125:'https://[2606:4700::1111]:4483/movie.mp4',126:'http://2130706433/website',127:'http://[::ffff:127.0.0.1]/website',128:'http://[fd00::1]/website',129:'http://[fe80::1]/website',130:'http://169.254.169.254/website'};
        const url=urls[cid]||(cid===105?'http://127.0.0.1/website':'https://unit.bilivideo.com/movie.mp4?test=owned');
        const item={url,length:1000,size:16};
        const result={durl:cid===104?[item,item]:cid===107?[]:[item]};
        if(cid===106)result.dash={video:[{}],audio:[{}]};
        res.end(JSON.stringify({code:cid===103?-101:0,result}));return;
      }
      if(['unit.bilivideo.com','unit.partner-cdn.net','8.8.8.8','[2606:4700::1111]'].includes(target.hostname)){
        const buf=Buffer.from([0,0,0,16,102,116,121,112,105,115,111,109,0,0,0,0]);
        res.writeHead(req.headers.range?206:200,{'content-type':'video/mp4','X-Seen-Range':req.headers.range||'',...(req.headers.range?{'content-range':'bytes 0-15/16'}:{})});res.end(buf);return;
      }
      res.writeHead(403);res.end('{}');return;
    }
    if (req.url === '/t4') {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({sites:[{key:'demo',name:'Demo',type:4,api:base+'/api/demo'}]}));
    } else if (req.url === '/api/demo?playlist') {
      res.setHeader('Content-Type','application/vnd.apple.mpegurl');
      res.end('#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="/api/key"\n../api/segment.ts\n');
    } else if (req.url === '/api/segment.ts') {
      res.setHeader('Content-Type','video/mp2t'); res.end(Buffer.from([0,1,255,42]));
    } else if (req.url === '/website') {
      res.setHeader('Content-Type','text/html'); res.end('<title>Local settings</title>');
    } else if (req.url === '/api/dash-external') {
      res.setHeader('Content-Type','application/dash+xml');
      res.end('<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><BaseURL>https://cdn.example.invalid/path/</BaseURL>'+
        '<Period><SegmentTemplate media="/cdn/$Number$.m4s"/></Period></MPD>');
    } else if (req.url === '/api/dash-partial') {
      const text='<MPD><BaseURL>/proxy/dash/</BaseURL></MPD>';
      res.writeHead(206,{'Content-Type':'application/dash+xml','Content-Range':`bytes 0-${Buffer.byteLength(text)-1}/${Buffer.byteLength(text)}`});
      res.end(text);
    } else if (req.url === '/api/dash-root') {
      res.setHeader('Content-Type','application/dash+xml');
      res.end('<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011">'+
        '<BaseURL>/proxy/dash/</BaseURL><Period><AdaptationSet><Representation>'+
        '<BaseURL>track.mp4</BaseURL><SegmentTemplate media="/proxy/dash/$Number$.m4s" initialization="/proxy/dash/init.mp4"/>'+
        '<SegmentBase><Initialization sourceURL="/proxy/dash/init2.mp4"/></SegmentBase>'+
        '</Representation></AdaptationSet></Period></MPD>');
    } else if (req.url.startsWith('/proxy/dash/')) {
      res.setHeader('Content-Type','video/mp4');res.end(Buffer.from([0,1,255,42]));
    } else if (req.method === 'PUT' && /^\/website\/api\/credential\/(quark|uc|baidu)\/cookie$/.test(req.url)) {
      const provider=req.url.split('/')[4];
      const chunks=[];for await(const c of req)chunks.push(c);
      const value=JSON.parse(Buffer.concat(chunks).toString('utf8')).value;
      credentialPuts[provider]++;
      credentialAttempts[value]=(credentialAttempts[value]||0)+1;
      res.statusCode=value==='synthetic-transient'&&credentialAttempts[value]===1?500:200;
      res.end('{}');
    } else if (req.url === '/spider/credentialprobe/1/category') {
      res.end(JSON.stringify({list:[],puts:credentialPuts,attempts:credentialAttempts}));
    } else if (req.url === '/api/network') {
      const response = await fetch(base+'/api/segment.ts');
      res.end(Buffer.from(await response.arrayBuffer()));
    } else if (req.url === '/api/redirect') {
      res.writeHead(302,{Location:'/api/segment.ts'});res.end();
    } else if (req.url === '/api/demo?play=fixture') {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({parse:0,url:base+'/spider/demo/3/proxy/token/hls/index.m3u8?sig=fixture'}));
    } else if (req.url === '/api/demo?play=quark_proxy') {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({
        parse:0,
        url:[
          '原画','https://drive.quark.cn/direct.mkv',
          '原画代理',base+'/spider/demo/3/proxy/quark/ab%2Bcd%2Fef%3D%3D/%E7%AC%AC01%E9%9B%86%20%5B4K%5D.mkv?fid=1',
          '自定义代理',base+'/mproxy/quark/My Movie [4K].mkv?sig=1'
        ],
        header:{'Cookie':'__pus=pus_tok; __puus=puus_tok','Referer':'https://pan.quark.cn/'}
      }));
    } else if (req.url.startsWith('/spider/demo/3/proxy/quark/')) {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({path:req.url,cookie:req.headers.cookie||'',range:req.headers.range||''}));
    } else if (req.url.startsWith('/proxy/quark/')) {
      res.writeHead(206,{'Content-Type':'text/plain','Content-Range':'bytes 0-3/4','X-Seen-Cookie':req.headers.cookie||''});
      res.end(Buffer.from([0x00,0xff,0xfe,0x2a]));
    } else if (req.url.startsWith('/mproxy/quark/')) {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({custom:true,path:req.url,cookie:req.headers.cookie||''}));
    } else if (req.url === '/spider/demo/3/proxy/token/hls/index.m3u8?sig=fixture') {
      res.setHeader('Content-Type','application/vnd.apple.mpegurl');
      res.end('#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="../key?sig=fixture"\n../segment.ts?sig=fixture\n');
    } else if (/^\/spider\/demo\/3\/proxy\/token\/(key|segment\.ts)\?sig=fixture$/.test(req.url)) {
      res.setHeader('Content-Type','application/octet-stream');res.end(Buffer.from([0,1,255,42]));
    } else if (req.url === '/api/demo?headers') {
      res.setHeader('Content-Type','application/json');res.end(JSON.stringify(req.headers));
    } else if (req.url === '/spider/sharedinit/1/init') {
      initCounts.shared=(initCounts.shared||0)+1;
      await new Promise(resolve=>setTimeout(resolve,180));initialized.shared=true;
      res.end('{}');
    } else if (req.url === '/spider/sharedinit/1/category') {
      res.statusCode=initialized.shared?200:503;
      res.end(JSON.stringify({list:[],initCount:initCounts.shared||0}));
    } else if (req.url === '/spider/flakyinit/1/init') {
      initCounts.flaky=(initCounts.flaky||0)+1;
      res.statusCode=initCounts.flaky===1?500:200;
      if(initCounts.flaky>1)initialized.flaky=true;
      res.end('{}');
    } else if (req.url === '/spider/flakyinit/1/category') {
      res.statusCode=initialized.flaky?200:503;
      res.end(JSON.stringify({list:[],initCount:initCounts.flaky||0}));
    } else if (req.url === '/spider/onlyhome/1/home') {
      res.end(JSON.stringify({class:[{type_id:'1',type_name:'fixture'}]}));
    } else if (req.url === '/spider/onlyhome/1/homeVod') {
      await new Promise(resolve=>setTimeout(resolve,4500));res.end(JSON.stringify({list:[]}));
    } else if (req.url === '/spider/failinghomevod/1/homeVod') {
      res.statusCode=500;res.end('{}');
    } else if (req.url === '/spider/directvod/1/home') {
      directHomeCalls++;res.end(JSON.stringify({class:[]}));
    } else if (req.url === '/spider/directvod/1/homeVod') {
      res.end(JSON.stringify({list:[],homeCalls:directHomeCalls}));
    } else if (req.method === 'POST' && req.url === '/spider/demo/3/category') {
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      const payload = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify({received: payload, list: []}));
    } else {res.statusCode=404;res.end();}
  });
  await new Promise(resolve => server.listen(9321,'0.0.0.0',resolve));
};
'''


class HostChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.old_opener=urllib.request._opener
        urllib.request.install_opener(urllib.request.build_opener(urllib.request.ProxyHandler({})))
        cls.node = os.environ.get('MARCOMOVIE_NODE') or shutil.which('node')
        if not cls.node:
            raise RuntimeError('Node is required for host regression checks')
        cls.temp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.temp.name)
        cls.hash = cls.install(FIXTURE)
        cls.ready = cls.root/'ready.json'
        cls.process = subprocess.Popen([cls.node, *shlex.split(os.environ.get('MARCOMOVIE_NODE_FLAGS','')), str(ROOT/'shared/catpaw/host.cjs'),
                                        str(cls.root), str(cls.ready)], stdin=subprocess.PIPE,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        deadline = time.monotonic()+8
        while not cls.ready.exists():
            if cls.process.poll() is not None or time.monotonic()>deadline:
                raise AssertionError('Node did not start')
            time.sleep(.02)
        state = json.loads(cls.ready.read_text())
        cls.origin = f'http://127.0.0.1:{state["port"]}'
        cls.base = cls.origin+'/'+state['secret']

    @classmethod
    def install(cls, source):
        data = source.encode()
        key = hashlib.sha256(data).hexdigest()
        folder = cls.root/key
        folder.mkdir(exist_ok=True)
        (folder/'index.cjs').write_bytes(data)
        return key

    @classmethod
    def tearDownClass(cls):
        cls.process.stdin.close()
        cls.process.wait(timeout=8)
        cls.process.stderr.close()
        cls.temp.cleanup()
        urllib.request.install_opener(cls.old_opener)

    def get(self, path, **headers):
        return urllib.request.urlopen(urllib.request.Request(self.base+path, headers=headers), timeout=8)

    def test_01_import_rewrites_ephemeral_backend(self):
        with self.get('/'+self.hash+'/t4') as response:
            row = json.load(response)['sites'][0]
        self.assertEqual(row['api'], self.base+'/'+self.hash+'/api/demo')

    def test_02_rejects_missing_capability_and_browser_origin(self):
        for address,headers in [(self.origin+'/health',{}),(self.base+'/health',{'Origin':'https://example.test'})]:
            with self.assertRaises(urllib.error.HTTPError) as failure:
                urllib.request.urlopen(urllib.request.Request(address,headers=headers))
            self.assertEqual(failure.exception.code,403)

    def test_03_playlist_keys_and_segments_keep_subscription(self):
        with self.get('/'+self.hash+'/api/demo?playlist') as response:
            body=response.read().decode()
        self.assertIn(self.base+'/'+self.hash+'/api/key',body)
        self.assertIn(self.base+'/'+self.hash+'/api/segment.ts',body)

    def test_04_binary_and_relative_redirect(self):
        with self.get('/'+self.hash+'/api/redirect') as response:
            self.assertEqual(response.read(),bytes([0,1,255,42]))

    def test_05_no_ambient_credentials_or_admin_routes(self):
        with self.get('/'+self.hash+'/api/demo?headers',Authorization='secret',Cookie='secret') as response:
            headers=json.load(response)
        self.assertNotIn('authorization',headers)
        self.assertNotIn('cookie',headers)
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.get('/'+self.hash+'/website/subscriptions')
        self.assertEqual(failure.exception.code,403)

    def test_06_verified_file_and_worker_failure(self):
        key=self.install('exports.start=()=>{throw Error("private details")};')
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.get('/'+key+'/t4')
        self.assertEqual(failure.exception.code,503)
        self.assertNotIn(b'private details',failure.exception.read())
        key=self.install('original')
        (self.root/key/'index.cjs').write_text('modified')
        with self.assertRaises(urllib.error.HTTPError):self.get('/'+key+'/t4')

    def test_07_two_bundles_release_and_reload(self):
        key=self.install(FIXTURE+'\n// another subscription')
        with self.get('/'+key+'/t4') as response:
            self.assertIn('/'+key+'/api/demo',json.load(response)['sites'][0]['api'])
        request=urllib.request.Request(self.base+'/'+key+'/_release',data=b'',method='POST')
        with urllib.request.urlopen(request,timeout=8) as response:self.assertTrue(json.load(response)['released'])
        with self.get('/'+key+'/t4') as response:self.assertEqual(response.status,200)

    def test_08_network_fetch_without_jit_or_wasm(self):
        with self.get('/'+self.hash+'/api/network') as response:
            self.assertEqual(response.read(),bytes([0,1,255,42]))

    def test_signed_spider_proxy_keeps_playlist_segments_and_blocks_admin(self):
        with self.get('/'+self.hash+'/api/demo?play=fixture') as response:
            play=json.load(response)['url']
        with urllib.request.urlopen(play,timeout=8) as response:
            text=response.read().decode()
        stem=self.base+'/'+self.hash+'/spider/demo/3/proxy/token/'
        self.assertIn(stem+'key?sig=fixture',text)
        self.assertIn(stem+'segment.ts?sig=fixture',text)
        with urllib.request.urlopen(stem+'segment.ts?sig=fixture',timeout=8) as response:
            self.assertEqual(response.read(),bytes([0,1,255,42]))
        for suffix in ['/spider/demo/3/website','/spider/demo/3/proxy/../../website',
                       '/spider/demo/3/proxy/%2e%2e/%2e%2e/website',
                       '/spider/demo/3/proxy/%2f..%2fwebsite']:
            with self.assertRaises(urllib.error.HTTPError) as failure:
                self.get('/'+self.hash+suffix)
            self.assertEqual(failure.exception.code,403)
        with self.assertRaises(urllib.error.HTTPError) as failure:
            urllib.request.urlopen(urllib.request.Request(play,data=b'',method='POST'),timeout=8)
        self.assertEqual(failure.exception.code,403)

    def test_torrent_stream_keeps_range_head_and_requires_read_only_safe_path(self):
        scope = '/' + self.hash
        for stream in ('/stream', '/stream.ts', '/spider/pomo/3/stream'):
            with self.subTest(stream=stream):
                suffix = scope + stream + '?fixture=1'
                with self.get(suffix, Range='bytes=1-3') as response:
                    self.assertEqual(response.status, 206)
                    self.assertEqual(response.headers['Content-Range'], 'bytes 1-3/4')
                    self.assertEqual(response.read(), bytes([0x00, 0xff, 0x2a]))
                head = urllib.request.Request(self.base + suffix, method='HEAD')
                with urllib.request.urlopen(head, timeout=8) as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(response.read(), b'')
                write = urllib.request.Request(self.base + suffix, data=b'', method='POST')
                with self.assertRaises(urllib.error.HTTPError) as rejected:
                    urllib.request.urlopen(write, timeout=8)
                self.assertEqual(rejected.exception.code, 403)
        with self.assertRaises(urllib.error.HTTPError) as rejected:
            self.get(scope + '/spider/pomo/3/stream/%2e%2e/admin')
        self.assertEqual(rejected.exception.code, 403)

    def test_09_settings_requires_ticket_and_rejects_foreign_origin(self):
        request=urllib.request.Request(self.base+'/'+self.hash+'/_manage',data=b'',method='POST')
        with urllib.request.urlopen(request,timeout=8) as response:url=json.load(response)['url']
        origin=url.split('/authorize/')[0]
        with self.assertRaises(urllib.error.HTTPError):urllib.request.urlopen(origin+'/website')
        cookies=http.cookiejar.CookieJar()
        browser=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies))
        with browser.open(url) as response:self.assertIn(b'Local settings',response.read())
        with self.assertRaises(urllib.error.HTTPError):urllib.request.urlopen(url)
        foreign=urllib.request.Request(origin+'/website',data=b'',headers={'Origin':'https://example.test'})
        with self.assertRaises(urllib.error.HTTPError) as failure:browser.open(foreign)
        self.assertEqual(failure.exception.code,403)
        with browser.open(origin+'/website') as response:self.assertEqual(response.status,200)

    def test_10_spider_category_forwards_json_and_base64_ext_filters(self):
        import base64
        import urllib.parse

        plain_ext = urllib.parse.quote(json.dumps({'cateId': 'scifi', 'area': 'US', 'yr': '2026'}))
        with self.get('/'+self.hash+'/api/spider/demo/3?ac=detail&t=1&pg=2&ext='+plain_ext) as response:
            received = json.load(response)['received']
        self.assertEqual(received['id'], '1')
        self.assertEqual(received['page'], 2)
        self.assertEqual(received['extend'], {'cateId': 'scifi', 'area': 'US', 'yr': '2026'})

        b64_ext = base64.urlsafe_b64encode(
            json.dumps({'class': '喜剧', 'area': '大陆', 'year': '2025', '__proto__': 'bad'}).encode('utf-8')
        ).decode('ascii').rstrip('=')
        with self.get('/'+self.hash+'/api/spider/demo/3?ac=detail&t=2&pg=1&ext='+b64_ext) as response:
            received_b64 = json.load(response)['received']
        self.assertEqual(received_b64['extend'], {'class': '喜剧', 'area': '大陆', 'year': '2025'})

    def test_11_quark_proxy_encoded_segments_cookies_partial_and_minted_routes(self):
        # Unminted custom route must stay blocked before play grants it.
        with self.assertRaises(urllib.error.HTTPError) as failure:
            self.get('/'+self.hash+'/mproxy/quark/My%20Movie%20%5B4K%5D.mkv?sig=1')
        self.assertEqual(failure.exception.code, 403)

        with self.get('/'+self.hash+'/api/demo?play=quark_proxy') as response:
            payload = json.load(response)
        proxy_url = payload['url'][3]
        custom_url = payload['url'][5].replace(' ', '%20').replace('[', '%5B').replace(']', '%5D')

        # Quark spider proxy with %2B/%2F/%3D and Chinese/[4K] segments preserves Cookie + Range.
        req = urllib.request.Request(
            proxy_url,
            headers={'Cookie': '__pus=pus_tok; __puus=puus_tok', 'Range': 'bytes=0-1023'},
        )
        with urllib.request.urlopen(req, timeout=8) as response:
            seen = json.load(response)
        self.assertEqual(seen['cookie'], '__pus=pus_tok; __puus=puus_tok')
        self.assertEqual(seen['range'], 'bytes=0-1023')
        self.assertIn('ab%2Bcd%2Fef%3D%3D', seen['path'])

        # Standard /proxy/quark/... preserves Cookie and streams 206 binary untouched even with text/plain.
        with self.get('/'+self.hash+'/proxy/quark/file.mkv',
                      Cookie='__puus=puus_tok', Range='bytes=0-3') as response:
            self.assertEqual(response.status, 206)
            self.assertEqual(response.headers.get('X-Seen-Cookie'), '__puus=puus_tok')
            self.assertEqual(response.read(), bytes([0x00, 0xff, 0xfe, 0x2a]))

        # Play-minted custom route with spaces/brackets is now allowed for GET with Cookie,
        # while traversal and admin paths remain 403.
        with urllib.request.urlopen(
            urllib.request.Request(custom_url, headers={'Cookie': '__puus=puus_tok'}),
            timeout=8,
        ) as response:
            custom_seen = json.load(response)
        self.assertTrue(custom_seen['custom'])
        self.assertEqual(custom_seen['cookie'], '__puus=puus_tok')

        for bad in ['/proxy/quark/%2e%2e/website', '/proxy/quark/%2f..%2fwebsite', '/mproxy/quark/unminted.mkv']:
            with self.assertRaises(urllib.error.HTTPError) as failure:
                self.get('/'+self.hash+bad)
            self.assertEqual(failure.exception.code, 403)


    def test_shared_initialization_cannot_be_skipped_by_concurrent_category(self):
        from concurrent.futures import ThreadPoolExecutor
        def category(_):
            with self.get('/'+self.hash+'/api/spider/sharedinit/1?t=1&pg=1') as response:
                return json.load(response)
        with ThreadPoolExecutor(max_workers=2) as pool:
            rows=list(pool.map(category,range(2)))
        self.assertEqual([row['initCount'] for row in rows],[1,1])

    def test_failed_initialization_is_not_cached_as_ready(self):
        route='/'+self.hash+'/api/spider/flakyinit/1?t=1&pg=1'
        with self.assertRaises(urllib.error.HTTPError) as failure:self.get(route)
        self.assertEqual(failure.exception.code,502)
        self.assertEqual(json.loads(failure.exception.read())['phase'],'init')
        with self.get(route) as response:self.assertEqual(json.load(response)['initCount'],2)

    def test_home_categories_do_not_wait_for_optional_slow_videos(self):
        before=time.monotonic()
        with self.get('/'+self.hash+'/api/spider/onlyhome/1') as response:
            self.assertEqual(json.load(response)['class'][0]['type_id'],'1')
        self.assertLess(time.monotonic()-before,3.5)

    def test_home_videos_call_does_not_repeat_home(self):
        with self.get('/'+self.hash+'/api/spider/directvod/1?_mm_home_vod=1') as response:
            self.assertEqual(json.load(response)['homeCalls'],0)

    def test_missing_optional_homevod_is_an_empty_list(self):
        with self.get('/'+self.hash+'/api/spider/nohomevod/1?_mm_home_vod=1') as response:
            self.assertEqual(json.load(response),{'list':[]})

    def test_dash_root_links_stay_inside_subscription_without_breaking_nested_baseurl(self):
        import xml.etree.ElementTree as ET
        with self.get('/'+self.hash+'/api/dash-root') as response:
            data=response.read()
        root=ET.fromstring(data)
        ns={'d':'urn:mpeg:dash:schema:mpd:2011'}
        stem=self.base+'/'+self.hash+'/proxy/dash/'
        self.assertEqual(root.find('d:BaseURL',ns).text,stem)
        representation=root.find('.//d:Representation',ns)
        self.assertEqual(representation.find('d:BaseURL',ns).text,'track.mp4')
        template=representation.find('d:SegmentTemplate',ns)
        self.assertEqual(template.attrib['media'],stem+'$Number$.m4s')
        self.assertEqual(template.attrib['initialization'],stem+'init.mp4')
        self.assertEqual(representation.find('.//d:Initialization',ns).attrib['sourceURL'],stem+'init2.mp4')
        with urllib.request.urlopen(stem+'init.mp4',timeout=8) as response:
            self.assertEqual(response.read(),bytes([0,1,255,42]))

    def test_foreign_dash_baseurl_does_not_rewrite_cdn_root_paths(self):
        with self.get('/'+self.hash+'/api/dash-external') as response:
            text=response.read().decode()
        self.assertIn('https://cdn.example.invalid/path/',text)
        self.assertIn('media="/cdn/$Number$.m4s"',text)

    def test_partial_dash_preserves_byte_range_representation(self):
        expected=b'<MPD><BaseURL>/proxy/dash/</BaseURL></MPD>'
        with self.get('/'+self.hash+'/api/dash-partial',Range='bytes=0-511') as response:
            self.assertEqual(response.status,206)
            self.assertEqual(response.read(),expected)
            self.assertEqual(response.headers['Content-Range'],f'bytes 0-{len(expected)-1}/{len(expected)}')

    def test_real_homevod_server_failure_is_not_hidden_as_optional(self):
        with self.assertRaises(urllib.error.HTTPError) as error:
            self.get('/'+self.hash+'/api/spider/failinghomevod/1?_mm_home_vod=1')
        self.assertEqual(error.exception.code,500)

    def credential_snapshot(self):
        with self.get('/'+self.hash+'/api/spider/credentialprobe/1?t=1&pg=1') as response:
            return json.load(response)

    def write_synthetic_pan(self, value):
        target=self.root/'wexfnwconfig.json'
        target.write_text(json.dumps({'pan':{'quark':{'cookie':value}}}),encoding='utf-8')
        # Ensure distinct millisecond mtimes even on fast/low-resolution hosts.
        stamp=time.time()+30
        os.utime(target,(stamp,stamp))
        return target

    def test_credentials_absent_provider_is_not_implicitly_signed_out(self):
        before=self.credential_snapshot()['puts']
        target=self.write_synthetic_pan('synthetic-present-only')
        try:
            after=self.credential_snapshot()['puts']
            self.assertEqual(after['quark'],before['quark']+1)
            self.assertEqual(after['uc'],before['uc'])
            self.assertEqual(after['baidu'],before['baidu'])
        finally:target.unlink(missing_ok=True)

    def test_transient_credential_failure_remains_retryable(self):
        target=self.write_synthetic_pan('synthetic-transient')
        try:
            first=self.credential_snapshot()
            self.assertEqual(first['attempts'].get('synthetic-transient'),1)
            second=self.credential_snapshot()
            self.assertEqual(second['attempts'].get('synthetic-transient'),2)
            third=self.credential_snapshot()
            self.assertEqual(third['attempts'].get('synthetic-transient'),2)
        finally:target.unlink(missing_ok=True)


    def bili_path(self, cid=101, **changes):
        import urllib.parse
        data={'aid':123,'cid':cid,'bvid':'BV1234567890','qn':32,'media':True}
        data.update(changes)
        return '/'+self.hash+'/spider/biliys/3/proxy/mpd/0?id='+urllib.parse.quote(json.dumps(data))

    def bili_stats(self):
        with self.get('/'+self.hash+'/api/bili-stats')as response:return json.load(response)

    def test_bili_durl_redirect_preserves_range_and_container(self):
        before=self.bili_stats()['calls']
        with self.get(self.bili_path(),Range='bytes=0-15',Cookie='CLIENT_CANARY',Authorization='CLIENT_CANARY')as response:
            self.assertEqual(response.status,206)
            self.assertEqual(response.headers['X-Seen-Range'],'bytes=0-15')
            self.assertEqual(response.headers['Content-Range'],'bytes 0-15/16')
            self.assertEqual(response.read()[4:8],b'ftyp')
            self.assertTrue(response.url.startswith(self.base+'/'+self.hash+'/spider/biliys/3/proxy/seg?url='))
        self.assertEqual(self.bili_stats()['calls'],before+1)

    def test_bili_healthy_dash_does_not_make_fallback_request(self):
        before=self.bili_stats()['calls']
        with self.get(self.bili_path(100))as response:
            self.assertEqual(response.status,200)
            self.assertIn(b'<MPD>',response.read())
        self.assertEqual(self.bili_stats()['calls'],before)

    def test_bili_unrelated_errors_and_non_pgc_are_not_rewritten(self):
        before=self.bili_stats()['calls']
        for path in [self.bili_path(102),self.bili_path(112),self.bili_path(media=False),self.bili_path(media='true'),self.bili_path(cid='evil'),self.bili_path(qn='32&url=evil'),self.bili_path(bvid='https://evil.invalid'),self.bili_path()+'&id={}']:
            with self.assertRaises(urllib.error.HTTPError)as error:self.get(path)
            self.assertIn(error.exception.code,(403,500))
        self.assertEqual(self.bili_stats()['calls'],before)

    def test_bili_errors_multi_part_and_unsafe_urls_are_never_partial_success(self):
        for cid in (103,104,105,106,107,108):
            with self.subTest(cid=cid),self.assertRaises(urllib.error.HTTPError)as error:self.get(self.bili_path(cid))
            self.assertEqual(error.exception.code,500)

    def test_bili_fallback_absolute_deadline_is_bounded(self):
        before=self.bili_stats()['aborted'];started=time.monotonic()
        with self.assertRaises(urllib.error.HTTPError)as error:self.get(self.bili_path(109))
        self.assertEqual(error.exception.code,500)
        self.assertLess(time.monotonic()-started,3.1)
        deadline=time.monotonic()+1
        while self.bili_stats()['aborted']==before and time.monotonic()<deadline:time.sleep(.02)
        self.assertGreater(self.bili_stats()['aborted'],before)

    def test_bili_client_close_cancels_metadata_request(self):
        import http.client,urllib.parse
        before=self.bili_stats();url=urllib.parse.urlsplit(self.base+self.bili_path(115))
        conn=http.client.HTTPConnection(url.hostname,url.port,timeout=4)
        conn.request('GET',url.path+'?'+url.query)
        limit=time.monotonic()+1.5
        while self.bili_stats()['calls']==before['calls']and time.monotonic()<limit:time.sleep(.02)
        self.assertGreater(self.bili_stats()['calls'],before['calls']);conn.close()
        limit=time.monotonic()+1
        while self.bili_stats()['aborted']==before['aborted']and time.monotonic()<limit:time.sleep(.02)
        self.assertGreater(self.bili_stats()['aborted'],before['aborted'])

    def test_bili_provider_CDN_and_nondefault_port_keep_range(self):
        for cid in (116,117,124,125):
            with self.subTest(cid=cid),self.get(self.bili_path(cid,url='http://127.0.0.1/ignored-input'),Range='bytes=0-15')as response:
                self.assertEqual(response.status,206)
                self.assertEqual(response.headers['X-Seen-Range'],'bytes=0-15')
                self.assertEqual(response.read()[4:8],b'ftyp')
                self.assertTrue(response.url.startswith(self.base+'/'+self.hash+'/spider/biliys/3/proxy/seg?url='))

    def test_bili_nonpublic_literals_and_oversized_redirects_rejected(self):
        for cid in (118,119,120,121,123,126,127,128,129,130):
            with self.subTest(cid=cid),self.assertRaises(urllib.error.HTTPError)as error:self.get(self.bili_path(cid))
            self.assertEqual(error.exception.code,500)

if __name__=='__main__': unittest.main()
