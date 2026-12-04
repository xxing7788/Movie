package com.pilipala.marcomovie;
import java.io.*;import java.net.*;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
public final class MetadataHttpChecks {
    static int checks;static volatile boolean block;static volatile int size=5;static volatile CountDownLatch entered,release;static final AtomicReference<Connection> current=new AtomicReference<>();
    static final AtomicInteger requests=new AtomicInteger();
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;System.out.println("PASS "+text);}
    static final class Connection extends HttpURLConnection {
        final CountDownLatch myRelease=release;boolean attached;
        Connection(URL url){super(url);current.set(this);requests.incrementAndGet();}
        void waiting(){RequestScope scope=RequestScope.current();attached=scope!=null&&scope.connections.contains(this);if(block){entered.countDown();for(;;)try{myRelease.await();break;}catch(InterruptedException ignored){}}}
        public int getResponseCode(){waiting();return url.getPath().equals("/redirect")?302:200;}
        public String getHeaderField(String key){return key.equals("Location")?"/image":null;}
        public InputStream getInputStream(){waiting();return new ByteArrayInputStream(new byte[size]);}
        public void disconnect(){myRelease.countDown();}public boolean usingProxy(){return false;}public void connect(){}
    }
    static void cancellation(boolean image)throws Exception {
        block=true;entered=new CountDownLatch(1);release=new CountDownLatch(1);RequestScope scope=new RequestScope();AtomicReference<Object> value=new AtomicReference<>();
        Thread caller=new Thread(()->{try{value.set(scope.call(()->image?MetadataHttpFlow.image("http://127.0.0.1/image"):MetadataHttpFlow.text("http://127.0.0.1/text")));}catch(Exception error){throw new RuntimeException(error);}});caller.start();
        try {
            check(entered.await(2,TimeUnit.SECONDS),"actual metadata HTTP helper reached the controlled connection");
            check(current.get().attached,"metadata HTTP must attach its connection to the request scope");scope.cancel();caller.join(1000);
            check(!caller.isAlive()&&value.get()==null&&scope.connections.isEmpty(),"cancel reaches the helper's active connection and prevents a late payload");
        }finally{scope.cancel();release.countDown();caller.interrupt();caller.join(2000);block=false;}
    }
    public static void main(String[] args)throws Exception {
        release=new CountDownLatch(0);entered=new CountDownLatch(0);
        URL.setURLStreamHandlerFactory(protocol->"http".equals(protocol)?new URLStreamHandler(){protected URLConnection openConnection(URL u)throws IOException{
            if(!u.getHost().equals("127.0.0.1"))throw new IOException("non-loopback synthetic request denied");return new Connection(u);}}:null);
        cancellation(args.length>0&&args[0].equals("--image"));if(args.length>0)return;cancellation(true);
        release=new CountDownLatch(0);RequestScope plain=new RequestScope();size=5;
        String text=plain.call(()->MetadataHttpFlow.text("http://127.0.0.1/text"));
        check(text.length()==5&&current.get().getRequestProperty("Referer").equals("synthetic-referer")&&plain.connections.isEmpty(),"ordinary metadata text/referrer and successful detach remain unchanged");
        int before=requests.get();byte[] bytes=plain.call(()->MetadataHttpFlow.image("http://127.0.0.1/redirect"));
        check(bytes.length==5&&requests.get()==before+2&&current.get().getRequestProperty("X-Synthetic-Artwork").equals("kept"),"image redirect resolution and artwork headers remain unchanged");
        size=9*1024*1024;check(plain.call(()->MetadataHttpFlow.image("http://127.0.0.1/large"))==null,"image helper retains existing eight-MiB response cap");
        size=3*1024*1024;check(plain.call(()->MetadataHttpFlow.text("http://127.0.0.1/text" )).length()<=2*1024*1024,"text helper retains its existing two-MiB read bound");
        System.out.println("ALL PASS MetadataHttpChecks: "+checks+" checks; actual helper bodies, fake URLConnections only");
    }
}
