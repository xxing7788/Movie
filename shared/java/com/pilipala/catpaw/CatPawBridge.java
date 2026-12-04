package com.pilipala.catpaw;

import java.io.*;
import java.net.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Process-owned, authenticated loopback bridge. Imported bundles are not a security sandbox. */
public final class CatPawBridge {
    public interface Handler { Object call(String sourceHash, String action, JSONObject opt) throws Exception; }
    public static volatile Handler handler;
    private static CatPawBridge instance;
    private final File root;
    private final ServerSocket server;
    private final String secret;
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(), r -> { Thread t = new Thread(r,"cat-host-message"); t.setDaemon(true); return t; });

    private CatPawBridge(File root) throws Exception {
        this.root = root.getCanonicalFile();
        byte[] random = new byte[32]; new SecureRandom().nextBytes(random); secret = hex(random);
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        File staging = new File(root,"bridge.tmp"), config = new File(root,"bridge.json");
        try (FileOutputStream out = new FileOutputStream(staging)) {
            out.write(new JSONObject().put("version",1).put("port",server.getLocalPort())
                    .put("secret",secret).toString().getBytes("UTF-8")); out.getFD().sync();
        }
        if (!staging.renameTo(config)) { server.close(); throw new IOException("宿主桥接配置写入失败"); }
        Thread accept = new Thread(() -> {
            while (!server.isClosed()) try {
                Socket socket = server.accept();
                try { clients.execute(() -> serve(socket)); }
                catch (RejectedExecutionException full) { socket.close(); }
            } catch (IOException closed) { break; }
        }, "cat-host-listener");
        accept.setDaemon(true); accept.start();
    }

    public static synchronized void start(File root) throws Exception {
        if (instance == null) instance = new CatPawBridge(root);
        else if (!instance.root.equals(root.getCanonicalFile())) throw new IOException("宿主桥接目录不一致");
    }

    static String hex(byte[] bytes) {
        StringBuilder s=new StringBuilder(); for(byte b:bytes) s.append(String.format(Locale.US,"%02x",b&255)); return s.toString();
    }
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b=new ByteArrayOutputStream(); int c;
        while ((c=in.read())!=-1) { if(c=='\n') return b.toString("US-ASCII").replaceFirst("\r$","");
            if(b.size()>=4096)throw new IOException("headers_limit"); b.write(c); }
        throw new EOFException();
    }
    private void serve(Socket socket) {
        try (Socket owned=socket) {
          try {
            socket.setSoTimeout(4000);
            InputStream in=socket.getInputStream(); String first=line(in);
            Map<String,String> headers=new HashMap<>(); int size=first.length();
            for (;;) { String l=line(in);size+=l.length();if(size>8192)throw new IOException("headers_limit");
                if(l.isEmpty())break;int colon=l.indexOf(':');if(colon<1)throw new IOException("invalid_header");
                String key=l.substring(0,colon).toLowerCase(Locale.ROOT);
                if(headers.put(key,l.substring(colon+1).trim())!=null)throw new IOException("duplicate_header"); }
            String hash=headers.get("x-cat-source"), key=headers.get("x-cat-key");
            boolean valid=hash!=null&&hash.matches("[a-f0-9]{64}")&&key!=null
                    && MessageDigest.isEqual(key.getBytes("US-ASCII"),hex(MessageDigest.getInstance("SHA-256")
                    .digest((secret+":"+hash).getBytes("UTF-8"))).getBytes("US-ASCII"));
            if (!first.equals("POST /msg HTTP/1.1") || headers.containsKey("origin")
                    || headers.containsKey("transfer-encoding")
                    || !("127.0.0.1:"+server.getLocalPort()).equals(headers.get("host")) || !valid) {
                respond(socket,403,new JSONObject().put("error","bridge_forbidden"));return;
            }
            String rawLength=headers.get("content-length");
            int length=Integer.parseInt(rawLength==null?"-1":rawLength);
            if(length<2||length>65536){respond(socket,413,new JSONObject().put("error","bridge_request_limit"));return;}
            byte[] body=new byte[length];new DataInputStream(in).readFully(body);
            JSONObject msg=new JSONObject(new String(body,"UTF-8"));String action=msg.optString("action","");
            if(!action.matches("[A-Za-z][A-Za-z0-9]{0,63}"))throw new IOException("invalid_action");
            JSONObject opt=msg.optJSONObject("opt");if(opt==null)opt=new JSONObject();
            Object result;
            // A subscription profile is an opaque backup belonging to ONE hash. It
            // never reads/writes app preferences, Gold login, or another bundle.
            if(action.equals("queryProfile")||action.equals("saveProfile"))result=profile(hash,action,opt);
            else {
                Handler current=handler;
                if(current==null){respond(socket,503,new JSONObject().put("error","bridge_activity_unavailable"));return;}
                try { result=current.call(hash,action,opt); }
                catch(UnsupportedOperationException unsupported){respond(socket,501,new JSONObject().put("error","bridge_action_unsupported").put("action",action));return;}
            }
            respond(socket,200,result==null?JSONObject.NULL:result);
          } catch (Exception failure) {
            // Never log payloads, source URLs, credentials or exception text.
            try { respond(socket,500,new JSONObject().put("error","bridge_request_failed")); } catch(Exception ignored) {}
          }
        } catch (IOException closed) { /* peer disconnected */ }
    }
    private synchronized Object profile(String hash,String action,JSONObject opt)throws Exception {
        File folder=new File(root,hash);
        if(!new File(folder,"index.cjs").isFile())throw new IOException("unknown_bundle");
        File file=new File(folder,"host-profile.json");
        if(action.equals("queryProfile")) {
            if(!file.isFile())return new JSONObject();
            if(file.length()>65536)throw new IOException("profile_limit");
            try(InputStream in=new FileInputStream(file)) {
                ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[4096];int n;
                while((n=in.read(b))!=-1){if(out.size()+n>65536)throw new IOException("profile_limit");out.write(b,0,n);}
                return new JSONObject(out.toString("UTF-8"));
            }
        }
        File temp=new File(folder,"host-profile.tmp");
        try(FileOutputStream out=new FileOutputStream(temp)){out.write(opt.toString().getBytes("UTF-8"));out.getFD().sync();}
        if(!temp.renameTo(file))throw new IOException("profile_save_failed");
        return true;
    }
    private static void respond(Socket socket,int status,Object value)throws Exception {
        byte[] body=String.valueOf(value).getBytes("UTF-8");
        if(body.length>1024*1024)throw new IOException("response_limit");
        OutputStream out=socket.getOutputStream();out.write(("HTTP/1.1 "+status+" Result\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: "+body.length+"\r\n\r\n").getBytes("US-ASCII"));out.write(body);out.flush();
    }
}
