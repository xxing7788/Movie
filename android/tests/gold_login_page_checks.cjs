'use strict';
const fs = require('node:fs'), vm = require('node:vm'), assert = require('node:assert/strict');
const page = fs.readFileSync(process.argv[2], 'utf8');
assert.match(page, /id=login/);
const script = page.match(/<script>([\s\S]*)<\/script>$/)[1];
let checks = 0;
function ok(v, message) {assert.ok(v, message); checks++;}
function make() {
  const context = vm.createContext({}, {codeGeneration:{strings:false,wasm:false}});
  vm.runInContext(`
    var now=100000,tid=0,timers={},calls=[],pending=[],challenges=[];
    var fields={phone:{value:'10000000000'},code:{value:'000000'},msg:{textContent:''},send:{disabled:false},login:{disabled:false}};
    var document={getElementById:function(id){return fields[id];}};
    var Date={now:function(){return now;}};
    function setTimeout(fn,delay){var id=++tid;timers[id]={fn:fn,at:now+delay};return id;}
    function clearTimeout(id){delete timers[id];}
    function tick(ms){now+=ms;for(var id of Object.keys(timers)){if(timers[id]&&timers[id].at<=now){var fn=timers[id].fn;delete timers[id];fn();}}}
    function response(data){return {ok:true,status:200,json:function(){return Promise.resolve(data);}};}
    function fetch(url,options){calls.push({url:url,options:options});
      if(url==='/geetest')return Promise.resolve(response({code:200,data:'fixture-id'}));
      return new Promise(function(resolve,reject){pending.push({url:url,resolve:resolve,reject:reject});});}
    function initGeetest4(options,callback){var c={options:options,destroyed:false,shown:0,
      showCaptcha:function(){this.shown++;},onSuccess:function(fn){this.success=fn;},
      onClose:function(fn){this.close=fn;},onError:function(fn){this.error=fn;},onReady:function(fn){this.ready=fn;},
      destroy:function(){this.destroyed=true;this.close();},
      getValidate:function(){return {captcha_output:'fixture-output',gen_time:'fixture-time',lot_number:'fixture-lot',pass_token:'fixture-pass'};}};
      challenges.push(c);callback(c);}
  `, context);
  vm.runInContext(script, context);
  return {run: code=>vm.runInContext(code, context, {timeout:1000})};
}
async function drain(){for(let i=0;i<20;i++)await Promise.resolve();}
async function challenge(c){c.run('sendCode()');await drain();c.run('challenges[0].ready();challenges[0].success()');await drain();}
(async()=>{
  let c=make();c.run('sendCode();sendCode()');await drain();
  ok(c.run('challenges.length===1'), 'repeat clicks cannot start another challenge');
  ok(c.run('challenges[0].shown===0'), 'wait until captcha is ready');
  c.run('challenges[0].ready();challenges[0].success();challenges[0].success();sendCode();doLogin()');await drain();
  ok(c.run('pending.length===1'), 'duplicate success/click/login cannot duplicate SMS');
  ok(c.run('fields.send.disabled&&fields.login.disabled'), 'disable while pending');
  ok(c.run("JSON.parse(pending.length&&calls[calls.length-1].options.body).captchaOutput==='fixture-output'"), 'captcha proof forwarded');
  c.run("pending[0].resolve(response({code:200}))");await drain();
  ok(c.run("fields.msg.textContent.indexOf('站点已接受')>=0&&!busy"), 'accepted request is not a delivery guarantee');
  c.run('sendCode()');await drain();ok(c.run('challenges.length===1'), 'cooldown prevents repeat SMS');
  c=make();await challenge(c);c.run('tick(35000)');await drain();
  ok(c.run("fields.msg.textContent.indexOf('超时')>=0&&!busy"), 'stalled fetch has explicit timeout without AbortController');
  c.run('sendCode()');await drain();ok(c.run('pending.length===1'), 'uncertain timeout does not retry');
  c.run('var messageBeforeLateResponse=fields.msg.textContent;pending[0].resolve(response({code:200}))');await drain();
  ok(c.run('fields.msg.textContent===messageBeforeLateResponse'), 'late result cannot overwrite current status');
  c=make();c.run('sendCode()');await drain();c.run('challenges[0].getValidate=function(){return false;};challenges[0].success()');await drain();
  ok(c.run("pending.length===0&&!busy&&fields.msg.textContent.indexOf('不完整')>=0"), 'incomplete proof fails visibly without sending');
  c=make();c.run('sendCode()');await drain();c.run('challenges[0].close()');
  ok(c.run("!busy&&fields.msg.textContent.indexOf('取消')>=0"), 'cancel unlocks');
  c=make();c.run('sendCode()');await drain();c.run('tick(120000)');await drain();c.run('challenges[0].success()');await drain();
  ok(c.run('!busy&&pending.length===0'), 'expired challenge cannot send');
  c=make();await challenge(c);c.run("pending[0].resolve(response({code:429,msg:'fixture rate limit'}))");await drain();
  ok(c.run("!busy&&fields.msg.textContent==='fixture rate limit'&&pending.length===1"), 'business error displayed without retry');
  c=make();await challenge(c);c.run("pending[0].resolve({ok:false,status:503})");await drain();
  ok(c.run("!busy&&fields.msg.textContent.indexOf('503')>=0"), 'HTTP error displayed');
  c=make();await challenge(c);c.run("pending[0].resolve({ok:true,json:function(){return Promise.reject(new Error('fixture invalid JSON'));}})");await drain();
  ok(c.run("!busy&&fields.msg.textContent.indexOf('invalid JSON')>=0"), 'invalid JSON unlocks');
  c=make();c.run('doLogin();doLogin()');await drain();
  ok(c.run("pending.length===1&&pending[0].url==='/login'"), 'login duplicate protection');
  c.run('tick(35000)');await drain();ok(c.run("!busy&&fields.msg.textContent.indexOf('超时')>=0"), 'login timeout unlocks');
  console.log('ALL PASS gold_login_page_checks: '+checks+' assertions; synthetic VM only, no network');
})().catch(e=>{console.error(e);process.exitCode=1;});
