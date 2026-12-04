package com.pilipala.marcomovie;
import com.pilipala.catpaw.CatPawHost;
import java.io.*;
import java.net.*;
import java.util.*;
import org.json.*;
/** Owned protocol fixture on real TV; does not import into user's configuration. */
public final class TvCatBridgeProbe extends TvHistorySourceProbe {
 static final String FIXTURE="\nconst http=require('node:http');\nexports.start=async()=>{\n let base='';\n const server=catServerFactory(async(req,res)=>{\n  res.setHeader('Content-Type','application/json');\n  if(req.url==='/t4'){res.statusCode=404;res.end();return;}\n  if(req.url==='/config'){\n   res.end(JSON.stringify({video:{sites:[{key:'fixture',name:'fixture',api:'/spider/fixture/1'}]},lives:[{name:'fixture live',api:'/spider/fixture/1',url:'opaque'}]}));return;\n  }\n  if(req.url==='/page'){\n   res.setHeader('Content-Type','text/html');res.end('<html><body>synthetic bridge page<script>new Image().src=\"/fixture.mp4\";</script></body></html>');return;\n  }\n  if(req.url==='/spider/fixture/1/sniff'){\n   let text='';for await(const b of req)text+=b;\n   const body=JSON.parse(text);\n   if(body.url.endsWith('/fixture.mp4')){res.setHeader('sniff_end','1');res.end('block');}else res.end('');return;\n  }\n  if(req.url==='/spider/fixture/1/init'){res.end('{}');return;}\n  if(req.url==='/spider/fixture/1/live'){\n   let text='';for await(const b of req)text+=b;\n   if(JSON.parse(text).url!=='opaque'){res.statusCode=400;res.end('{}');return;}\n   res.end('#EXTM3U\\n#EXTINF:-1,fixture channel\\n'+base+'/api/stream\\n');return;\n  }\n  if(req.url==='/spider/fixture/1/action'){\n   let text='';for await(const b of req)text+=b;\n   const action=JSON.parse(text).action;\n   if(action==='profile'){\n    await messageToDart({action:'saveProfile',opt:{synthetic:true}});\n    res.end(JSON.stringify(await messageToDart({action:'queryProfile'})));return;\n   }\n   if(action==='legacy'){\n    const result=await new Promise((resolve,reject)=>{\n     const data=JSON.stringify({action:'getPlayInfo'});\n     const call=http.request({hostname:'127.0.0.1',port:catDartServerPort(),path:'/msg',method:'POST',headers:{'Content-Length':Buffer.byteLength(data)}},reply=>{\n      let body='';reply.on('data',b=>body+=b);reply.on('end',()=>resolve({status:reply.statusCode,empty:Object.keys(JSON.parse(body)).length===0}));\n     });call.on('error',reject);call.end(data);\n    });res.end(JSON.stringify(result));return;\n   }\n   if(action==='toast'){res.end(JSON.stringify(await messageToDart({action:'toast',opt:{message:'CatPaw bridge mute test'}})));return;}\n   if(action==='web'){res.end(JSON.stringify(await messageToDart({action:'openInternalWebview',opt:{url:base+'/page'}})));return;}\n   if(action==='sniff'){\n    const found=await messageToDart({action:'sniff',opt:{url:base+'/page',intercept:base+'/spider/fixture/1/sniff',timeout:8000}});\n    res.end(JSON.stringify({url_found:found.url.endsWith('/fixture.mp4'),has_headers:!!found.headers}));return;\n   }\n   res.statusCode=404;res.end('{}');return;\n  }\n  res.statusCode=404;res.end('{}');\n });\n await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));\n base='http://127.0.0.1:'+server.address().port;\n};\n";
 @Override public void onCreate(android.os.Bundle value){
  android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
  audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(value);
 }
 @Override void history()throws Exception {report.put("history_source_records",ui(()->activity.watchHistoryRecords().size()));}
 @Override void sourceCase()throws Exception {
  CatPawHost host=new CatPawHost(getTargetContext());String logical=null;
  try {
   String config=source(()->host.install(FIXTURE));JSONObject root=new JSONObject(config);
   logical=root.getJSONArray("sites").getJSONObject(0).getString("api");
   final String api=logical;Cms.Site site=null;
   for(Cms.Site s:Cms.parseConfig(config,"https://fixture.invalid/config").sites)if(api.equals(s.api))site=s;
   final Cms.Site fixture=site;check(fixture!=null,"synthetic_bundle_installed_without_config_write");
   CatPawEngine engine=ui(()->new CatPawEngine(activity,fixture));
   check(new JSONObject(source(()->engine.action("profile"))).optBoolean("synthetic"),"bridge_profile_roundtrip_on_tv");
   JSONObject legacy=new JSONObject(source(()->engine.action("legacy")));
   check(legacy.optInt("status")==200&&legacy.optBoolean("empty"),"original_port_msg_contract_authenticated_and_playback_isolated");
   check("true".equals(source(()->engine.action("toast"))),"toast_bridge_acknowledged");
   check("true".equals(source(()->engine.action("web"))),"internal_webview_bridge_opened");
   android.os.SystemClock.sleep(800);ui(()->{CatPawAppBridge.close(activity);return null;});
   JSONObject sniff=new JSONObject(source(()->engine.action("sniff")));
   check(sniff.optBoolean("url_found")&&sniff.optBoolean("has_headers"),"real_webview_intercept_sniff_end_contract");
   List<LiveCatalog.Source> lives=LiveCatalog.sources(config,"https://fixture.invalid/config");
   check(lives.size()==1&&lives.get(0).plugin!=null&&lives.get(0).plugin.api.equals(api),"explicit_live_metadata_and_plugin_identity_preserved");
   LiveCatalog.Catalog channels=source(()->LiveCatalog.load(lives.get(0),(s,url)->new CatPawEngine(activity,s).liveContent(url)));
   check(channels.channelCount()==1&&channels.streamCount()==1,"live_endpoint_m3u_and_local_url_resolution");
   report.put("synthetic_protocol_checks_only",true).put("live_broadcast_playback_tested",false);
  } finally {
   ui(()->{CatPawAppBridge.close(activity);return null;});
   if(logical!=null){final String address=logical;source(()->{host.release(address);return null;});
    String hash=new URI(logical).getHost();File folder=new File(getTargetContext().getFilesDir(),"catpaw/"+hash);
    if(hash.matches("[a-f0-9]{64}"))erase(folder);
   }
  }
 }
 void erase(File file)throws Exception{
  File root=new File(getTargetContext().getFilesDir(),"catpaw").getCanonicalFile();
  if(!file.getCanonicalPath().startsWith(root.getPath()+File.separator))throw new IOException("cleanup_outside_fixture");
  if(file.isDirectory()){File[] children=file.listFiles();if(children!=null)for(File c:children)erase(c);}
  if(file.exists()&&!file.delete())throw new IOException("fixture_cleanup_failed");
 }
}
