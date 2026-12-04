package com.pilipala.marcomovie;

import java.util.*;

/** Optional six-entry/15-minute live cache, scoped by an opaque Activity token.
 * Keys/models never keep an Activity; cache lifetime is distinct from its UI.
 * Request cancellation and cache clear serialize with commit, not only reads. */
final class LiveCatalogCache<T> {
    interface Guard { boolean current(); }
    static final class Owner {
        private volatile boolean closed;
        private long nextContext;
        private final List<ContextRef> contexts=new ArrayList<>();
        private static final class ContextRef {
            final java.lang.ref.WeakReference<Object> value;final long id;
            ContextRef(Object value,long id){this.value=new java.lang.ref.WeakReference<>(value);this.id=id;}
        }
        boolean active(){return !closed;}
        /** Identity, not identityHashCode/equality, without retaining old configs. */
        synchronized long contextId(Object context){
            if(closed||context==null)return 0;
            Iterator<ContextRef> it=contexts.iterator();while(it.hasNext()){ContextRef ref=it.next();Object value=ref.value.get();if(value==null)it.remove();else if(value==context)return ref.id;}
            long id=++nextContext;contexts.add(new ContextRef(context,id));return id;
        }
    }
    private static final class Key {
        final Owner owner; final String selector;
        Key(Owner owner, String selector) { this.owner=owner; this.selector=selector; }
        @Override public int hashCode() { return 31*System.identityHashCode(owner)+selector.hashCode(); }
        @Override public boolean equals(Object value) {
            if (!(value instanceof Key)) return false;
            Key other=(Key)value; return owner==other.owner&&selector.equals(other.selector);
        }
    }
    private final LinkedHashMap<Key, Value<T>> entries = new LinkedHashMap<>(8,.75f,true);
    private final Set<Ticket> requests = Collections.newSetFromMap(new IdentityHashMap<Ticket,Boolean>());
    private final int limit;
    private final long ttlMs;
    private long epoch;
    private static final class Value<T> { final T data; final long at; Value(T data,long at){this.data=data;this.at=at;} }
    LiveCatalogCache() { this(6,15L*60*1000); }
    LiveCatalogCache(int limit,long ttlMs) { if(limit<1||ttlMs<1)throw new IllegalArgumentException("Positive live cache budgets required");this.limit=limit;this.ttlMs=ttlMs; }

    synchronized Ticket open(Owner owner,String selector) {
        java.util.Objects.requireNonNull(owner,"owner");java.util.Objects.requireNonNull(selector,"selector");
        Ticket ticket=new Ticket(new Key(owner,selector),epoch,RequestScope.current());
        requests.add(ticket);
        if(ticket.parent!=null){ticket.parent.cancelListeners.add(ticket.cancel);if(ticket.parent.cancelled)ticket.close();}
        if(owner.closed)ticket.close();
        return ticket;
    }
    final class Ticket implements AutoCloseable {
        final Key key; final long expectedEpoch; final RequestScope parent;
        final Runnable cancel=this::close;
        private boolean closed;
        Ticket(Key key,long epoch,RequestScope parent){this.key=key;expectedEpoch=epoch;this.parent=parent;}
        private boolean current(){return !closed&&!key.owner.closed&&expectedEpoch==epoch&&(parent==null||!parent.cancelled)&&!Thread.currentThread().isInterrupted();}
        T get(){synchronized(LiveCatalogCache.this){if(!current())return null;Value<T> value=entries.get(key);if(value==null)return null;if(System.currentTimeMillis()-value.at>ttlMs){entries.remove(key);return null;}return value.data;}}
        boolean commit(T value,Guard guard){synchronized(LiveCatalogCache.this){if(!current()||!guard.current())return false;entries.put(key,new Value<>(value,System.currentTimeMillis()));while(entries.size()>limit)entries.remove(entries.keySet().iterator().next());return true;}}
        boolean valid(Guard guard){synchronized(LiveCatalogCache.this){return current()&&guard.current();}}
        @Override public void close(){synchronized(LiveCatalogCache.this){if(closed)return;closed=true;requests.remove(this);if(parent!=null)parent.cancelListeners.remove(cancel);}}
    }
    void clear(){invalidate(null);}
    void closeOwner(Owner owner){invalidate(owner);}
    private void invalidate(Owner owner){
        List<RequestScope> cancel=new ArrayList<>();
        synchronized(this){
            if(owner==null){epoch++;entries.clear();}else{owner.closed=true;Iterator<Key> keys=entries.keySet().iterator();while(keys.hasNext())if(keys.next().owner==owner)keys.remove();}
            for(Ticket ticket:new ArrayList<>(requests))if(owner==null||ticket.key.owner==owner){if(ticket.parent!=null)cancel.add(ticket.parent);ticket.close();}
        }
        // Socket/group cleanup must not run under the cache monitor.
        for(RequestScope scope:cancel)scope.cancel();
    }
    synchronized int size(){return entries.size();}
    synchronized int requests(){return requests.size();}
}
