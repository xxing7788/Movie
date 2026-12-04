package com.pilipala.marcomovie;
import java.lang.reflect.*;
import java.util.*;
public final class HomeCategoryFlowChecks {
    static int checks;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;System.out.println("PASS "+message);}
    static HomeCategoryFlow.State state(CategoryListingCache owner) throws Exception {
        for(Constructor<?> c:HomeCategoryFlow.State.class.getDeclaredConstructors()) {
            c.setAccessible(true);
            if(c.getParameterCount()==1)return (HomeCategoryFlow.State)c.newInstance("same-source");
            if(c.getParameterCount()==2)return (HomeCategoryFlow.State)c.newInstance("same-source",owner.newScope());
        }
        throw new AssertionError("No actual State constructor");
    }
    static Object cache(HomeCategoryFlow.State state)throws Exception {
        Field f=HomeCategoryFlow.State.class.getDeclaredField("categoryCache");f.setAccessible(true);return f.get(state);
    }
    static void put(Object cache,String key,Cms.Listing value)throws Exception {
        for(Method m:cache.getClass().getDeclaredMethods())if(m.getName().equals("put")&&m.getParameterCount()==2){m.setAccessible(true);m.invoke(cache,key,value);return;}
        ((Map)cache).put(key,value);
    }
    static Cms.Listing listing(int count){Cms.Listing list=new Cms.Listing();list.pageCount=7;
        for(int i=0;i<count;i++){Cms.Video v=new Cms.Video();v.id="v"+i;v.title="title";list.videos.add(v);}return list;}
    public static void main(String[] args)throws Exception {
        CategoryListingCache owner=new CategoryListingCache();HomeCategoryFlow h=new HomeCategoryFlow();h.state=state(owner);
        if(args.length>0){Object cache=cache(h.state);for(int i=0;i<1000;i++)put(cache,"cat"+i,listing(1));
            // Scope.size is package-private; old Map.size is public.
            int retained;if(cache instanceof Map)retained=((Map)cache).size();else retained=((CategoryListingCache.Scope)cache).size();
            check(retained<=CategoryListingCache.MAX_ENTRIES,"actual Home State category cache must be bounded");return;}
        Object scope=cache(h.state);
        for(int i=0;i<1000;i++)put(scope,"cat"+i,listing(1));
        check(((CategoryListingCache.Scope)scope).size()<=CategoryListingCache.MAX_ENTRIES,"actual new Home State enforces the optional cache entry cap");
        owner.clear();HomeCategoryFlow.State second=state(owner);put(cache(second),"movies",listing(2));put(scope,"movies",listing(10));
        check(((CategoryListingCache.Scope)cache(second)).get("movies").videos.size()==2,"actual State namespaces do not reuse another navigation entry even for the same site");
        h.state.category="movies";
        check(h.restoreCachedCategory("movies",false),"actual restore method accepts complete cached first page");
        check(h.state.videos.size()==10&&h.state.pages==7&&h.state.ready&&h.draws==1&&!h.appended&&h.restores==1,"actual restoration preserves pagination/draw and back-focus callbacks");
        h.state.videos.clear();check(h.restoreCachedCategory("movies",true)&&h.restores==1,"explicit category selection does not steal focus through back-restore");
        h.state.selectedFilters.put("year","2026");h.state.videos.clear();h.draws=0;
        check(!h.restoreCachedCategory("movies",false)&&h.state.videos.isEmpty()&&h.draws==0,"filtered request never shows an unfiltered cached page");
        h.state.selectedFilters.clear();owner.clear();h.chooseCategoryTail("movies",false);
        check(h.loads==1&&h.state.videos.isEmpty(),"actual cache-miss branch re-fetches instead of showing an empty success");
        Cms.Listing all=listing(1000);h.state.videos.addAll(all.videos);h.state.page=5;h.state.pages=9;h.state.windowStart=360;
        h.state.libraryScroll=777;h.state.libraryFocus="home-video:700";h.a.current.focus=h.state.libraryFocus;
        put(scope,"discard",listing(20));owner.clear();
        check(h.state.videos.size()==1000&&h.state.page==5&&h.state.pages==9&&h.state.windowStart==360
            &&h.state.libraryScroll==777&&h.state.libraryFocus.equals("home-video:700"),"memory trim cannot truncate loaded pages or reset retained scroll/focus state");
        check(h.windowSize()==360&&h.windowEnd()==720,"actual retained-card window policy remains unchanged");
        h.showWindow(720);check(h.state.windowStart==720&&h.windowEnd()==1000&&h.a.current.focus.equals("home-video:720")&&h.a.scroll==0,"actual buffered-next-window keeps remote focus on first new card");
        h.showWindow(360);check(h.windowEnd()==720&&h.a.current.focus.equals("home-video:360"),"actual earlier window still restores older retained movies");
        h.busy=true;h.showWindow(0);check(h.state.windowStart==360,"busy paging guard is preserved");
        h.busy=false;h.showWindow(1000);h.showWindow(-1);check(h.state.windowStart==360,"invalid window bounds are preserved");
        owner.close();check(h.state.videos.size()==1000&&h.state.libraryScroll==777,"Activity cache close releases only optional models");
        System.out.println("ALL PASS HomeCategoryFlowChecks: "+checks+" checks; actual State/restore/window bodies, not Android focus rendering");
    }
}
