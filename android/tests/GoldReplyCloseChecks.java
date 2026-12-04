package com.pilipala.marcomovie;
import java.io.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;import okhttp3.*;import okio.*;
/** Real pinned OkHttp/Okio objects; controllable body avoids timing-dependent socket races. */
public final class GoldReplyCloseChecks {
 static int checks;static void check(boolean value,String text){if(!value)throw new AssertionError(text);checks++;}
 static final class BodyFixture {
  final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);final AtomicInteger reads=new AtomicInteger(),physicalCloses=new AtomicInteger(),cancelCalls=new AtomicInteger();
  final boolean releaseOnCancel;final RequestScope scope=new RequestScope();final GoldHttpTransport.Reply reply;final Runnable cancel;
  BodyFixture(boolean releaseOnCancel)throws Exception{
   this.releaseOnCancel=releaseOnCancel;AsyncTimeout timeout=new AsyncTimeout();timeout.timeout(15,TimeUnit.SECONDS);
   Source raw=new Source(){public long read(Buffer sink,long n)throws IOException{reads.incrementAndGet();entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new IOException("synthetic test fence expired");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException("synthetic interruption");}if(cancelCalls.get()>0)throw new InterruptedIOException("synthetic cancellation");sink.writeByte(65);return 1;}public Timeout timeout(){return Timeout.NONE;}public void close(){physicalCloses.incrementAndGet();}};
   BufferedSource source=Okio.buffer(timeout.source(raw));ResponseBody body=new ResponseBody(){public MediaType contentType(){return null;}public long contentLength(){return -1;}public BufferedSource source(){return source;}};
   Response response=new Response.Builder().request(new Request.Builder().url("http://127.0.0.1/synthetic").build()).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body).build();
   cancel=()->{cancelCalls.incrementAndGet();if(this.releaseOnCancel)release.countDown();};
   reply=scope.call(()->{scope.cancelListeners.add(cancel);return new GoldHttpTransport.Reply(response,cancel);});
  }
  void cleanup(){release.countDown();try{reply.close();}catch(RuntimeException ignored){}}
 }
 static Throwable read(GoldHttpTransport.Reply reply){try{reply.body().read();return null;}catch(Throwable e){return e;}}
 static void deferredClose()throws Exception{
  BodyFixture f=new BodyFixture(false);ExecutorService pool=Executors.newFixedThreadPool(2);Future<Throwable> read=null;
  try{
   read=pool.submit(()->read(f.reply));check(f.entered.await(2,TimeUnit.SECONDS),"real AsyncTimeout source entered before close");
   Future<Throwable> close=pool.submit(()->{try{f.reply.close();return null;}catch(Throwable e){return e;}});
   Throwable failure=close.get(1,TimeUnit.SECONDS);if(failure!=null)System.out.println("same_AsyncTimeout_unbalanced_exception="+(failure instanceof IllegalStateException&&"Unbalanced enter/exit".equals(failure.getMessage())));check(failure==null,"Gold response close must not race an active body read");check(f.reply.body()==f.reply.body(),"one owned stream per response");
   check(f.cancelCalls.get()==1,"active close cancels the call exactly once");check(f.physicalCloses.get()==0,"physical response close deferred until active read unwinds");check(!f.scope.cancelListeners.contains(f.cancel),"scope listener released at close request");
   f.release.countDown();check(read.get(2,TimeUnit.SECONDS)instanceof IOException,"cancelled reader exits with ordinary IO failure");check(f.physicalCloses.get()==1,"deferred response close has one owner");
   f.reply.close();check(f.physicalCloses.get()==1&&f.cancelCalls.get()==1,"repeat close is idempotent");check(read(f.reply)instanceof IOException,"closed response rejects new reads");
  }finally{f.cleanup();if(read!=null)try{read.get(2,TimeUnit.SECONDS);}catch(Exception ignored){}pool.shutdownNow();}
 }
 static void scopeCancelBeforeClose()throws Exception{
  BodyFixture f=new BodyFixture(false);ExecutorService pool=Executors.newFixedThreadPool(2);Future<Throwable> reader=null;
  try{reader=pool.submit(()->read(f.reply));check(f.entered.await(2,TimeUnit.SECONDS),"scope-first reader entered");f.scope.cancel();check(f.cancelCalls.get()==1,"scope cancellation reached the call before body close");
   Future<Throwable> close=pool.submit(()->{try{f.reply.close();return null;}catch(Throwable e){return e;}});Throwable failure=close.get(1,TimeUnit.SECONDS);
   if(failure!=null)System.out.println("scope_first_same_unbalanced_exception="+(failure instanceof IllegalStateException&&"Unbalanced enter/exit".equals(failure.getMessage())));
   check(failure==null,"Gold cancelled response close must await reader unwind");check(f.physicalCloses.get()==0,"call cancellation alone is not a read-unwind fence");f.release.countDown();check(reader.get(2,TimeUnit.SECONDS)instanceof IOException&&f.physicalCloses.get()==1,"scope-first deferred close completes after read unwind");
  }finally{f.cleanup();pool.shutdownNow();}
 }
 static void simultaneousCloses()throws Exception{
  BodyFixture f=new BodyFixture(true);ExecutorService pool=Executors.newFixedThreadPool(10);Future<Throwable> reader=null;
  try{reader=pool.submit(()->read(f.reply));check(f.entered.await(2,TimeUnit.SECONDS),"second active reader entered");Future<?>[] closes=new Future<?>[8];for(int i=0;i<closes.length;i++)closes[i]=pool.submit(f.reply::close);for(Future<?> close:closes)close.get(2,TimeUnit.SECONDS);check(reader.get(2,TimeUnit.SECONDS)instanceof IOException,"cancel releases blocked body reader");check(f.cancelCalls.get()==1&&f.physicalCloses.get()==1,"simultaneous close/cancel/finalizer has exactly one body owner");}finally{f.cleanup();pool.shutdownNow();}
 }
 static void streamCloseAndPendingReader()throws Exception{
  BodyFixture f=new BodyFixture(false);ExecutorService pool=Executors.newFixedThreadPool(3);Future<Throwable> first=null,second=null;
  try{first=pool.submit(()->read(f.reply));check(f.entered.await(2,TimeUnit.SECONDS),"first stream read entered");CountDownLatch pending=new CountDownLatch(1);second=pool.submit(()->{pending.countDown();return read(f.reply);});check(pending.await(1,TimeUnit.SECONDS),"second read waiting");
   Future<Throwable> close=pool.submit(()->{try{f.reply.body().close();return null;}catch(Throwable e){return e;}});check(close.get(1,TimeUnit.SECONDS)==null,"InputStream.close shares response ownership and does not wait for stalled read");f.release.countDown();check(first.get(2,TimeUnit.SECONDS)instanceof IOException&&second.get(2,TimeUnit.SECONDS)instanceof IOException,"active and waiting readers see cancellation rather than AsyncTimeout state failure");check(f.reads.get()==1&&f.physicalCloses.get()==1,"waiting read never re-enters source after close");
  }finally{f.cleanup();pool.shutdownNow();}
 }
 static void normalClose()throws Exception{
  BodyFixture f=new BodyFixture(false);try{f.release.countDown();check(f.reply.body().read()==65,"ordinary body reads preserve bytes");f.reply.close();check(f.cancelCalls.get()==0&&f.physicalCloses.get()==1,"normal idle body close retains graceful connection reuse path");check(!f.scope.cancelListeners.contains(f.cancel),"normal close also drops request scope listener");}finally{f.cleanup();}
 }
 public static void main(String[]args)throws Exception{if(args.length>0&&"scope-first".equals(args[0])){scopeCancelBeforeClose();return;}deferredClose();scopeCancelBeforeClose();simultaneousCloses();streamCloseAndPendingReader();normalClose();System.out.println("GoldReplyCloseChecks: "+checks+" passed (real pinned OkHttp/Okio, no device/provider)");}
}
