package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Synthetic model budget/ownership checks, not Android rendering or PSS. */
public final class CategoryListingCacheChecks {
    static int checks;
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++; System.out.println("PASS " + message);
    }
    static Cms.Listing listing(int count) {
        Cms.Listing result = new Cms.Listing(); result.page = 1; result.pageCount = 9;
        for (int i=0; i<count; i++) { Cms.Video v=new Cms.Video(); v.id="v"+i; v.title="title"+i; result.videos.add(v); }
        return result;
    }
    static void bounds(CategoryListingCache cache, int count, int items, long bytes) {
        check(cache.size()<=count && cache.retainedVideos()<=items && cache.estimatedBytes()<=bytes,
                "entry/item/estimated UTF16 payload budgets hold together");
    }
    public static void main(String[] args) throws Exception {
        CategoryListingCache cache=new CategoryListingCache(3,10,10000);
        CategoryListingCache.Scope a=cache.newScope(),b=cache.newScope();
        a.put("same",listing(2)); b.put("same",listing(3));
        check(a.get("same").videos.size()==2 && b.get("same").videos.size()==3,"source/navigation namespaces cannot alias identical category names");
        a.put("older",listing(1)); a.get("same"); a.put("newest",listing(1));
        check(b.get("same")==null && a.get("same")!=null,"LRU is shared across all navigation scopes, not a per-page multiplier");
        a.put("items",listing(8)); bounds(cache,3,10,10000);
        check(a.get("items").videos.size()==8,"valid complete page retained, never a partial prefix");
        Cms.Listing huge=listing(11);a.put("oversize",huge);
        check(a.get("oversize")==null && huge.videos.size()==11,"oversized page is a cache miss without truncating source videos");
        a.put("replace",listing(1)); a.put("replace",huge);
        check(a.get("replace")==null,"oversized replacement removes stale previous page");
        a.put("gone",listing(1));b.put("kept",listing(1));a.clear();
        check(a.size()==0 && b.get("kept")!=null,"scope clear does not flush other navigation namespaces");
        cache.clear();check(cache.size()==0 && cache.retainedVideos()==0 && cache.estimatedBytes()==0,"memory trim resets cache accounting");
        a.put("after-trim",listing(1));check(a.get("after-trim")!=null,"memory trim permits a later fresh cache fill");

        cache=new CategoryListingCache(5,50,6000);a=cache.newScope();
        Cms.Listing rich=listing(1);Cms.Video v=rich.videos.get(0);
        v.poster="poster";v.remarks="remarks";v.year="2026";v.area="area";v.genre="genre";
        v.actor="actor";v.director="director";v.description="description";v.action="folder";v.tag="tag";v.doubanScore="9.1";
        Cms.Line line=new Cms.Line();line.name="line";Cms.Episode e=new Cms.Episode();e.name="episode";e.url="https://fixture.invalid/signed?a=1";
        e.headers.put("Referer","https://fixture.invalid/");e.media.put("options",new JSONObject().put("nested",new JSONArray().put("keep")));
        line.episodes.add(e);v.lines.add(line);a.put("rich",rich);
        rich.videos.clear();v.title="changed";line.name="changed";e.headers.clear();e.media.getJSONObject("options").getJSONArray("nested").put("mutated");
        Cms.Listing hit=a.get("rich");Cms.Video frozen=hit.videos.get(0);
        check(hit.page==1 && hit.pageCount==9 && frozen.title.equals("title0"),"cache owns its complete model and pagination snapshot");
        check(frozen.poster.equals("poster") && frozen.remarks.equals("remarks") && frozen.year.equals("2026")
                && frozen.area.equals("area") && frozen.genre.equals("genre") && frozen.actor.equals("actor")
                && frozen.director.equals("director") && frozen.description.equals("description") && frozen.action.equals("folder")
                && frozen.tag.equals("tag") && frozen.doubanScore.equals("9.1"),"all listing metadata survives the cache boundary");
        check(frozen.lines.get(0).name.equals("line") && frozen.lines.get(0).episodes.get(0).headers.size()==1
                && frozen.lines.get(0).episodes.get(0).media.getJSONObject("options").getJSONArray("nested").length()==1,
                "episode headers and nested media options cannot be mutated by original active models");
        frozen.lines.clear();hit.videos.clear();check(a.get("rich").videos.get(0).lines.size()==1,"cache hits do not expose mutable internal snapshots");
        long before=cache.estimatedBytes();a.get("rich").videos.get(0).description=new String(new char[100000]);
        check(cache.estimatedBytes()==before,"caller mutation cannot invalidate retained byte accounting");
        Cms.Listing payload=listing(1);payload.videos.get(0).description=new String(new char[4000]);a.put("payload",payload);
        check(a.get("payload")==null && payload.videos.get(0).description.length()==4000,"UTF16 metadata budget rejects a large single entry intact");
        payload=listing(1);line=new Cms.Line();e=new Cms.Episode();e.headers.put("X-Test",new String(new char[4000]));line.episodes.add(e);payload.videos.get(0).lines.add(line);a.put("header",payload);
        check(a.get("header")==null,"episode headers contribute to the payload budget");
        e.headers.clear();e.media.put("large",new String(new char[4000]));a.put("json",payload);
        check(a.get("json")==null,"nested media JSON contributes without serializing an over-budget payload");
        e.media=new JSONObject();e.media.put("self",e.media);a.put("cycle",payload);
        check(a.get("cycle")==null,"cyclic JSON cannot recurse indefinitely or break active playback data");
        e.media=new JSONObject();JSONObject deep=e.media;for(int i=0;i<20;i++){JSONObject next=new JSONObject();deep.put("next",next);deep=next;}a.put("deep",payload);
        check(a.get("deep")==null,"deep plugin media remains usable outside optional cache but is not recursively copied");

        cache.close();a.put("late",listing(1));
        check(a.get("late")==null && cache.size()==0 && cache.estimatedBytes()==0,"closed Activity budget cannot be repopulated by stale states");
        CategoryListingCache other=new CategoryListingCache();other.newScope().put("fresh",listing(1));
        check(other.size()==1,"replacement Activity/private space has an independent live budget");

        final CategoryListingCache concurrent=new CategoryListingCache(12,96,60000);
        final CountDownLatch start=new CountDownLatch(1);final AtomicReference<Throwable> failure=new AtomicReference<>();
        List<Thread> threads=new ArrayList<>();
        for(int worker=0;worker<6;worker++) {
            final int index=worker;Thread t=new Thread(()->{try{start.await();CategoryListingCache.Scope scope=concurrent.newScope();
                for(int i=0;i<300;i++){scope.put("cat"+(i%20),listing(8));scope.get("cat"+(i%20));if(i%13==0)scope.clear();if(index==0&&i%31==0)concurrent.clear();}
            }catch(Throwable error){failure.compareAndSet(null,error);}});threads.add(t);t.start();
        }
        start.countDown();for(Thread t:threads){t.join(10000);check(!t.isAlive(),"concurrent cache worker completes without lock inversion");}
        if(failure.get()!=null)throw new AssertionError(failure.get());bounds(concurrent,12,96,60000);
        concurrent.close();check(concurrent.size()==0 && concurrent.retainedVideos()==0,"concurrent mutations and trim preserve exact final accounting");
        System.out.println("ALL PASS CategoryListingCacheChecks: "+checks+" checks; synthetic models only");
    }
}
