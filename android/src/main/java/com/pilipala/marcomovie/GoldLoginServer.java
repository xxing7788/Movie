package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.util.Locale;
import org.json.JSONObject;

/**
 * 电视上的金牌影院登录：本机起一个只服务局域网的小页面，手机扫码打开、走站点自己的
 * 手机号 + 短信验证码 + 极验流程。手机与电视在局域网通信，电视将请求提交给站点，
 * 成功后把 token 保存在本机；手机号和验证结果不会发送给额外的中转服务。
 */
final class GoldLoginServer {
    private static ServerSocket server;
    private static Thread worker;
    private static String address = "";
    private static GoldAccountRepository.Binding owner;
    private static GoldLoginConnections connections;
    private static final GoldLoginSession SESSION = new GoldLoginSession();

    private static final String PAGE =
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>金牌影院 · 电视登录</title><style>body{font-family:-apple-system,BlinkMacSystemFont,'PingFang SC',sans-serif;background:#0f1318;color:#e9eef5;margin:0;padding:22px}.box{background:#171d25;border-radius:14px;padding:18px;max-width:460px;margin:0 auto}h1{font-size:20px;margin:0 0 8px}p.tip{color:#9aa7b6;font-size:13px;line-height:1.6;margin:0 0 16px}label{display:block;font-size:13px;margin:14px 0 6px;color:#9aa7b6}input{width:100%;box-sizing:border-box;padding:12px;border:1px solid #2b3542;border-radius:9px;font-size:16px;background:#0f1318;color:#fff}button{width:100%;padding:13px;border:0;border-radius:9px;background:#2f7d50;color:#fff;font-size:16px;margin-top:16px}button.sec{background:#243040;color:#cfe1f5}#msg{margin-top:16px;font-size:14px;color:#c7d2de;line-height:1.6;min-height:24px}</style><div class=box><h1>金牌影院 · 电视登录</h1><p class=tip>在手机上完成登录后，电视会自动获得登录状态并解锁蓝光线路。验证码由金牌影院发送。</p><label>手机号</label><input id=phone type=tel inputmode=numeric placeholder=\"请输入手机号\"><button class=sec id=send onclick=sendCode()>获取验证码</button><label>验证码</label><input id=code type=text inputmode=numeric maxlength=6 placeholder=\"6 位验证码\"><button id=login onclick=doLogin()>登录</button><div id=msg></div></div><script src=\"https://static.geetest.com/v4/gt4.js\"></script><script>\n"
            + "var loginSession='__GOLD_LOGIN_SESSION__';\n"
            + "var busy=false,sendUntil=0,attempt=0;\n"
            + "function say(s){document.getElementById('msg').textContent=s;}\n"
            + "function lock(value){busy=value;document.getElementById('send').disabled=value;document.getElementById('login').disabled=value;}\n"
            + "function request(p,o){\n"
            + "  return new Promise(function(resolve,reject){\n"
            + "    var done=false,controller=typeof AbortController==='function'?new AbortController():null;\n"
            + "    var timer=setTimeout(function(){\n"
            + "      if(done)return;done=true;if(controller)controller.abort();\n"
            + "      reject(new Error('请求超时，发送结果未知。请先检查短信，稍后再重试，勿连续点击。'));\n"
            + "    },35000);\n"
            + "    function finish(error,value){if(done)return;done=true;clearTimeout(timer);if(error)reject(error);else resolve(value);}\n"
            + "    var options={method:o?'POST':'GET',cache:'no-store',headers:{'X-Gold-Login-Session':loginSession}};\n"
            + "    if(o){options.headers['Content-Type']='application/json';options.body=JSON.stringify(o);}\n"
            + "    if(controller)options.signal=controller.signal;\n"
            + "    Promise.resolve().then(function(){return fetch(p,options);}).then(function(r){\n"
            + "      if(!r.ok)throw new Error('电视登录服务返回 HTTP '+r.status);\n"
            + "      return r.json();\n"
            + "    }).then(function(value){\n"
            + "      if(!value||typeof value.code==='undefined')throw new Error('电视登录服务返回格式异常');\n"
            + "      finish(null,value);\n"
            + "    }).catch(function(e){finish(e);});\n"
            + "  });\n"
            + "}\n"
            + "function sendCode(){\n"
            + "  if(busy)return;\n"
            + "  if(Date.now()<sendUntil){say('请等待一分钟并检查短信后再重试，勿重复发送。');return;}\n"
            + "  var phone=document.getElementById('phone').value.replace(/\\D/g,'');\n"
            + "  if(!/^1\\d{10}$/.test(phone)){say('请输入正确的中国大陆手机号（11 位）');return;}\n"
            + "  lock(true);var id=++attempt,captcha=null,submitted=false,finished=false;\n"
            + "  var timer=setTimeout(function(){end('安全验证等待超时，请重新获取验证码。');},120000);\n"
            + "  function end(message){\n"
            + "    if(finished||id!==attempt)return;finished=true;clearTimeout(timer);lock(false);\n"
            + "    if(message)say(message);\n"
            + "    if(captcha&&typeof captcha.destroy==='function')try{captcha.destroy();}catch(ignored){}\n"
            + "  }\n"
            + "  say('正在加载安全验证…');\n"
            + "  request('/geetest').then(function(j){\n"
            + "    if(finished||id!==attempt)return;\n"
            + "    if(j.code!==200||!j.data)throw new Error(j.msg||'安全验证不可用');\n"
            + "    if(typeof initGeetest4!=='function')throw new Error('安全验证脚本未加载，请检查手机网络');\n"
            + "    initGeetest4({captchaId:j.data,product:'bind',protocol:'https://'},function(c){\n"
            + "      if(finished||id!==attempt){if(c.destroy)c.destroy();return;}captcha=c;\n"
            + "      c.onSuccess(function(){\n"
            + "        if(finished||submitted||id!==attempt)return;\n"
            + "        try{\n"
            + "          var v=c.getValidate();\n"
            + "          if(!v||!v.captcha_output||!v.gen_time||!v.lot_number||!v.pass_token)\n"
            + "            throw new Error('安全验证结果不完整，请重新验证');\n"
            + "          submitted=true;clearTimeout(timer);say('正在发送验证码…');\n"
            + "          var payload={mobile:phone,countryCode:'CN',countryName:'中国',sendType:0,\n"
            + "            captchaOutput:v.captcha_output,genTime:v.gen_time,lotNumber:v.lot_number,\n"
            + "            passToken:v.pass_token,fingerprint:''};\n"
            + "          // A lost response may still mean SMS was accepted. Do not automatically retry.\n"
            + "          sendUntil=Date.now()+60000;\n"
            + "          request('/sendcode',payload).then(function(x){\n"
            + "            end(x.code===200?'站点已接受发送请求，请留意短信并填写验证码':(x.msg||('发送失败 '+x.code)));\n"
            + "          }).catch(function(e){end('发送未确认：'+e.message);});\n"
            + "        }catch(e){end('安全验证失败：'+e.message);}\n"
            + "      });\n"
            + "      c.onClose(function(){if(!submitted)end('已取消安全验证');});\n"
            + "      if(typeof c.onError==='function')c.onError(function(){if(!submitted)end('安全验证加载失败，请检查手机网络后重试');});\n"
            + "      if(typeof c.onReady==='function')c.onReady(function(){if(!finished&&!submitted&&id===attempt)c.showCaptcha();});\n"
            + "      else c.showCaptcha();\n"
            + "    });\n"
            + "  }).catch(function(e){end('安全验证失败：'+e.message);});\n"
            + "}\n"
            + "function doLogin(){\n"
            + "  if(busy)return;\n"
            + "  var phone=document.getElementById('phone').value.replace(/\\D/g,''),code=document.getElementById('code').value.replace(/\\D/g,'');\n"
            + "  if(!/^1\\d{10}$/.test(phone)||code.length!==6){say('请填写正确的手机号和 6 位验证码');return;}\n"
            + "  lock(true);say('正在登录…');\n"
            + "  request('/login',{mobile:phone,code:code,countryCode:'CN'}).then(function(x){\n"
            + "    say(x.code===200?'登录成功，电视已获得登录状态':(x.msg||('登录失败 '+x.code)));lock(false);\n"
            + "  }).catch(function(e){say('登录未确认：'+e.message);lock(false);});\n"
            + "}\n"
            + "</script>";

    private GoldLoginServer() {}

    static synchronized String start() throws Exception {
        final GoldAccountRepository.Binding account = GoldEngine.accountBinding();
        if (!GoldEngine.accountCurrent(account)) throw new IOException("请重新打开登录窗口");
        if (server != null && !server.isClosed()) {
            if (owner == account) return address;
            stop();
        }
        String ip = null;
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (network == null || network.isLoopback() || !network.isUp()) continue;
            Enumeration<InetAddress> addresses = network.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress candidate = addresses.nextElement();
                if (candidate instanceof Inet4Address && candidate.isSiteLocalAddress()) {
                    ip = candidate.getHostAddress();
                    break;
                }
            }
            if (ip != null) break;
        }
        if (ip == null) ip = "127.0.0.1";
        server = new ServerSocket(0, 8, InetAddress.getByName(ip));
        final ServerSocket listener = server;
        final GoldLoginConnections clients = new GoldLoginConnections();
        connections = clients;
        owner = account;
        final long session = SESSION.begin();
        final String nonce = java.util.UUID.randomUUID().toString().replace("-", "");
        address = "http://" + ip + ":" + server.getLocalPort() + "/?session=" + nonce;
        worker =
                new Thread(
                        () -> {
                            while (!listener.isClosed()) {
                                try {
                                    Socket socket = listener.accept();
                                    clients.accept(socket, client -> serve(client, session, nonce, account));
                                } catch (Exception e) {
                                    if (listener.isClosed()) return;
                                }
                            }
                        },
                        "gold-login-accept");
        worker.setDaemon(true);
        worker.start();
        return address;
    }

    static synchronized void stop() {
        SESSION.invalidate();
        if (connections != null) connections.close();
        connections = null;
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        server = null;
        worker = null;
        address = "";
        owner = null;
    }

    static synchronized void stopFor(GoldAccountRepository.Binding binding) {
        if (binding != null && owner == binding) stop();
    }

    private static synchronized void stop(long session) {
        if (SESSION.current(session)) stop();
    }

    private static void serve(Socket socket, long session, String nonce,
            GoldAccountRepository.Binding account) {
        try {
            if (!SESSION.current(session)) return;
            socket.setSoTimeout(20000);
            InputStream raw = socket.getInputStream();
            String request = readLine(raw);
            if (request == null) return;
            String[] head = request.split(" ");
            String method = head.length > 0 ? head[0] : "GET";
            String path = head.length > 1 ? head[1] : "/";
            int length = 0;
            boolean lengthSeen = false;
            int headerChars = 0, headerCount = 0;
            String suppliedSession = "";
            String line;
            while ((line = readLine(raw)) != null && !line.isEmpty()) {
                headerChars += line.length() + 2;
                if (++headerCount > 64 || headerChars > 16384) throw new IOException("请求头过大");
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    if (lengthSeen) throw new IOException("重复的请求长度");
                    lengthSeen = true;
                    try { length = Integer.parseInt(line.substring(15).trim()); }
                    catch (NumberFormatException invalid) { throw new IOException("无效请求长度"); }
                    if (length < 0 || length > 64 * 1024) throw new IOException("请求正文过大");
                }
                if (line.toLowerCase(Locale.ROOT).startsWith("x-gold-login-session:"))
                    suppliedSession = line.substring(line.indexOf(':') + 1).trim();
            }
            byte[] bytes = new byte[length];
            int offset = 0;
            while (offset < bytes.length) {
                int read = raw.read(bytes, offset, bytes.length - offset);
                if (read < 0) throw new IOException("请求正文不完整");
                offset += read;
            }
            String body = new String(bytes, 0, offset, "UTF-8");
            String out;
            String type = "text/html; charset=utf-8";
            boolean apiRequest = "/geetest".equals(path) || "/sendcode".equals(path) || "/login".equals(path);
            if (apiRequest && (!SESSION.current(session) || !nonce.equals(suppliedSession)
                    || !GoldEngine.accountCurrent(account))) {
                type = "application/json; charset=utf-8";
                out = "{\"code\":410,\"msg\":\"二维码已失效，请重新扫码登录\"}";
            } else if ("/geetest".equals(path) && "GET".equals(method)) {
                type = "application/json; charset=utf-8";
                try {
                    JSONObject root =
                            GoldEngine.api(account,
                                    "/anonymous/getGeeTestId", new java.util.HashMap<>());
                    JSONObject data = root.optJSONObject("data");
                    String id = data == null ? "" : data.optString("geeTestId");
                    if (id.isEmpty()) throw new IOException("站点未返回安全验证 ID");
                    out = "{\"code\":200,\"data\":\"" + escape(id) + "\"}";
                } catch (Exception e) {
                    out = "{\"code\":500,\"msg\":\"" + escape(e.getMessage()) + "\"}";
                }
            } else if ("/sendcode".equals(path) && "POST".equals(method)) {
                type = "application/json; charset=utf-8";
                try {
                    out = GoldEngine.postJson(account, "/anonymous/user/getMobileAuthCode", requestBody(body)).toString();
                } catch (Exception e) {
                    out = "{\"code\":500,\"msg\":\"" + escape(e.getMessage()) + "\"}";
                }
            } else if ("/login".equals(path) && "POST".equals(method)) {
                type = "application/json; charset=utf-8";
                try {
                    JSONObject root =
                            GoldEngine.postJson(account, "/anonymous/user/loginByMobile", requestBody(body));
                    JSONObject data = root.optJSONObject("data");
                    String token = GoldLoginState.checkedToken(data == null ? null : data.opt("token"));
                    SESSION.complete(session, () -> GoldEngine.saveToken(account, token));
                    out = "{\"code\":200,\"msg\":\"登录成功\"}";
                } catch (Exception e) {
                    out = "{\"code\":500,\"msg\":\"" + escape(e.getMessage()) + "\"}";
                }
            } else if ("GET".equals(method) && ("/?session=" + nonce).equals(path)) {
                out = PAGE.replace("__GOLD_LOGIN_SESSION__", nonce);
            } else {
                type = "application/json; charset=utf-8";
                out = "{\"code\":404}";
            }
            byte[] data = out.getBytes("UTF-8");
            OutputStream stream = socket.getOutputStream();
            stream.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: "
                                    + type
                                    + "\r\nContent-Length: "
                                    + data.length
                                    + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                            .getBytes("ASCII"));
            stream.write(data);
            stream.flush();
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') line.write(c);
            if (line.size() > 8192) throw new IOException("请求行过大");
        }
        if (c < 0 && line.size() == 0) return null;
        return new String(line.toByteArray(), "US-ASCII");
    }

    private static String requestBody(String body) throws Exception {
        // The site's generated SDK takes {dto: ...} as a JavaScript argument but sends
        // dto itself on the wire. login's macUserLoginDto follows the same convention.
        return new JSONObject(body).toString();
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", " ");
    }

    static Bitmap qr(String content, int sizePx) {
        try {
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx);
            int[] pixels = new int[sizePx * sizePx];
            for (int y = 0; y < sizePx; y++) {
                for (int x = 0; x < sizePx; x++) {
                    pixels[y * sizePx + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888);
        } catch (Exception e) {
            return null;
        }
    }

    static String status(MainActivity a) {
        String token = a.prefs.getString(Prefs.GOLD_TOKEN, "");
        return GoldLoginState.status(token, a.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, false));
    }

    private static void updateSettingStatus(MainActivity a) {
        if (a.body == null) return;
        View view = a.body.findViewWithTag("settings-gold-login-status");
        if (view instanceof TextView) ((TextView) view).setText(status(a));
    }

    /** 设置页里的入口：显示二维码 + 地址，手机扫码完成站点自己的登录。 */
    static void show(MainActivity a) {
        if (a.isFinishing() || a.isDestroyed() || a.switchingPrivacy || !a.foreground) return;
        GoldEngine.attach(a);
        final GoldAccountRepository.Binding account = a.goldAccountBinding;
        LinearLayout column = new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        column.setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6));

        String url;
        try {
            // Each QR starts a new login attempt. Keep the old stored account until
            // the new login succeeds; old windows and in-flight responses expire.
            stop();
            url = start();
        } catch (Exception e) {
            url = "";
        }
        final long session = SESSION.id();
        ImageView code = new ImageView(a);
        Bitmap bitmap = url.isEmpty() ? null : qr(url, a.dp(180));
        if (bitmap != null) code.setImageBitmap(bitmap);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(a.dp(180), a.dp(180));
        codeLp.topMargin = a.dp(6);
        column.addView(code, codeLp);

        TextView link = a.text(url.isEmpty() ? "局域网地址不可用，请检查网络" : url, 14, 0xff9aa7b6);
        link.setTextColor(0xff9aa7b6);
        link.setGravity(Gravity.CENTER);
        link.setPadding(0, a.dp(10), 0, a.dp(4));
        column.addView(link, new LinearLayout.LayoutParams(-1, -2));

        TextView note =
                a.text(
                        "手机扫码：输入手机号 → 获取验证码 → 登录。成功后当前状态会立即更新。"
                                + "重新扫码可替换过期账号；新登录失败不会清除原账号。关闭窗口后本二维码失效。",
                        12,
                        0xff7f8b99);
        note.setTextColor(0xff7f8b99);
        note.setGravity(Gravity.CENTER);
        column.addView(note, new LinearLayout.LayoutParams(-1, -2));

        TextView state = a.text("当前：" + status(a), 13, 0xffcfe1f5);
        state.setTextColor(0xffcfe1f5);
        state.setGravity(Gravity.CENTER);
        state.setPadding(0, a.dp(10), 0, 0);
        column.addView(state, new LinearLayout.LayoutParams(-1, -2));

        AppDialog dialog = new AppDialog.Builder(a)
                .setTitle("金牌影院登录")
                .setView(column)
                .setWide(true)
                .setPositiveButton("关闭", null)
                .setNegativeButton("重新扫码登录", (d, which) -> show(a))
                .show();
        GoldLoginObserver observer = new GoldLoginObserver(a.prefs, action -> a.ui.post(action), () -> {
            if (a.isFinishing() || a.isDestroyed() || !GoldEngine.accountCurrent(account)) return;
            state.setText("当前：" + status(a));
            updateSettingStatus(a);
        });
        dialog.setOnDismissListener(ignored -> {
            observer.close();
            // The old dialog's deferred dismiss must not stop a newly reopened server.
            stop(session);
            if (!a.isFinishing() && !a.isDestroyed() && GoldEngine.accountCurrent(account)) updateSettingStatus(a);
        });
    }
}
