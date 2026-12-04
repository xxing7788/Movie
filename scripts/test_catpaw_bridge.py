"""Real Node worker bridge + action/live regressions; all endpoints and data synthetic."""
import hashlib
import json
import threading
import unittest
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlencode
from test_catpaw_host import HostChecks as BaseChecks, FIXTURE

EXTRA = r'''
    } else if (req.url === '/api/bridge-global') {
      res.end(JSON.stringify(await global.messageToDart({action:'fixture',opt:{synthetic:true}})));
    } else if (req.url === '/api/bridge-legacy') {
      const data = await new Promise((resolve,reject) => {
        const body=JSON.stringify({action:'fixture',opt:{synthetic:true}});
        const call=http.request('http://127.0.0.1:'+catDartServerPort()+'/msg',{
          method:'POST',headers:{'Content-Length':Buffer.byteLength(body)}},reply=>{
            let text='';reply.on('data',b=>text+=b);reply.on('end',()=>resolve(JSON.parse(text)));
          });call.on('error',reject);call.end(body);
      });res.end(JSON.stringify(data));
    } else if (req.url === '/spider/action/1/action') {
      const chunks=[];for await(const b of req)chunks.push(b);
      res.end(Buffer.concat(chunks));
    } else if (req.url === '/spider/failaction/1/action') {
      res.statusCode=500;res.end('{"error":"synthetic"}');
    } else if (req.url === '/spider/failaction/1/detail') {
      res.end('{"bad_fallback":true}');
    } else if (req.url === '/spider/fallback/1/detail') {
      const chunks=[];for await(const b of req)chunks.push(b);res.end(Buffer.concat(chunks));
    } else if (req.url === '/spider/live/1/live') {
      res.end('#EXTM3U\n#EXTINF:-1,fixture\n'+base+'/api/segment.ts\n');
    } else if (req.url === '/spider/oldlive/1/liveContent') {
      res.end('{"channels":[{"name":"fixture","urls":["'+base+'/api/segment.ts"]}]}');
'''

class BridgeChecks(BaseChecks):
    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        cls.bridge_secret='e'*64
        owner=cls
        class Bridge(BaseHTTPRequestHandler):
            def log_message(self,*args): pass
            def do_POST(self):
                source=self.headers.get('X-Cat-Source','')
                expected=hashlib.sha256((owner.bridge_secret+':'+source).encode()).hexdigest()
                valid=self.path=='/msg' and self.headers.get('X-Cat-Key')==expected and len(source)==64 and (owner.root/source/'index.cjs').is_file()
                self.rfile.read(int(self.headers.get('Content-Length','0')))
                body=json.dumps({'authenticated':valid,'source_match':source==owner.hash}).encode()
                self.send_response(200 if valid else 403);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
        cls.bridge_server=ThreadingHTTPServer(('127.0.0.1',0),Bridge)
        threading.Thread(target=cls.bridge_server.serve_forever,daemon=True).start()
        (cls.root/'bridge.json').write_text(json.dumps({'version':1,'port':cls.bridge_server.server_port,'secret':cls.bridge_secret}))
        cls.hash=cls.install(FIXTURE.replace('    } else {res.statusCode=404;res.end();}',EXTRA+'    } else {res.statusCode=404;res.end();}'))

    @classmethod
    def tearDownClass(cls):
        cls.bridge_server.shutdown();cls.bridge_server.server_close();super().tearDownClass()

    def test_bridge_global_and_original_port_http(self):
        for route in ('global','legacy'):
            with self.get('/'+self.hash+'/api/bridge-'+route) as response:
                self.assertEqual(json.load(response),{'authenticated':True,'source_match':True})

    def test_modern_start_option_bridge_is_injected(self):
        fixture="""const http=require('node:http'); exports.start=async(options)=>{const server=options.serverFactory(async(req,res)=>{res.end(JSON.stringify(await options.messageToDart({action:'fixture'})));});await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));};"""
        key=self.install(fixture)
        with self.get('/'+key+'/api/fixture') as response:
            self.assertEqual(json.load(response),{'authenticated':True,'source_match':False})

    def test_explicit_live_config_is_not_dropped(self):
        fixture="""const http=require('node:http'); exports.start=async()=>{const server=catServerFactory((req,res)=>{if(req.url==='/config')res.end(JSON.stringify({video:{sites:[{key:'fixture',api:'/spider/fixture/1'}]},lives:[{name:'live',api:'/spider/fixture/1',url:'opaque'}]}));else{res.statusCode=404;res.end();}});await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));};"""
        key=self.install(fixture)
        with self.get('/'+key+'/t4') as response: config=json.load(response)
        self.assertEqual(config['lives'][0]['api'],self.base+'/'+key+'/api/spider/fixture/1')
        self.assertEqual(config['lives'][0]['url'],'opaque')

    def test_original_global_live_route_discovery(self):
        fixture="""const http=require('node:http'); exports.start=async()=>{let base='';const server=catServerFactory((req,res)=>{if(req.url==='/live'){if(req.method==='GET'){res.statusCode=405;res.end();}else res.end('#EXTM3U\\n#EXTINF:-1,fixture\\n'+base+'/live/channel.ts\\n');}else if(req.url==='/live/channel.ts')res.end(Buffer.from([71,1,2,3]));else{res.statusCode=404;res.end();}});await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));base='http://127.0.0.1:'+server.address().port;};"""
        key=self.install(fixture)
        with self.get('/'+key+'/_live') as response: text=response.read().decode()
        self.assertIn(self.base+'/'+key+'/live/channel.ts',text)
        with self.get('/'+key+'/live/channel.ts') as response:self.assertEqual(response.read(),bytes([71,1,2,3]))

    def test_global_live_real_failure_not_hidden_as_empty_list(self):
        fixture="""const http=require('node:http'); exports.start=async()=>{const server=catServerFactory((req,res)=>{res.statusCode=req.url==='/live'?503:404;res.end('{}');});await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));};"""
        key=self.install(fixture)
        with self.assertRaises(urllib.error.HTTPError) as failure:self.get('/'+key+'/_live')
        self.assertEqual(failure.exception.code,503)

    def test_bridge_capability_never_added_to_other_requests(self):
        with self.get('/'+self.hash+'/api/demo?headers') as response:
            headers=json.load(response)
        self.assertNotIn('x-cat-key',headers);self.assertNotIn('x-cat-source',headers)

    def test_native_action_and_missing_route_fallback(self):
        for name,key in [('action','action'),('fallback','id')]:
            with self.get('/'+self.hash+'/api/spider/'+name+'/1?'+urlencode({'_mm_action':'synthetic'})) as response:
                self.assertEqual(json.load(response),{key:'synthetic'})

    def test_action_500_is_not_replayed_as_detail(self):
        with self.assertRaises(urllib.error.HTTPError) as error:
            self.get('/'+self.hash+'/api/spider/failaction/1?_mm_action=synthetic')
        self.assertEqual(error.exception.code,500)

    def test_live_routes_keep_capability_and_body(self):
        for name in ('live','oldlive'):
            with self.get('/'+self.hash+'/api/spider/'+name+'/1?_mm_live=opaque') as response:
                raw=response.read().decode()
            self.assertIn(self.base+'/'+self.hash+'/api/segment.ts',raw)

del BaseChecks
if __name__=='__main__': unittest.main()
