package com.pilipala.catpaw;
import java.util.*;
/** Synthetic host only. Never starts Node or makes a network request. */
public class CatPawHost {
    public static final Map<String,String> addresses=new HashMap<>();
    public static final List<String> refreshed=new ArrayList<>();
    public CatPawHost(Object context){}
    public String subscriptionAddress(String hash){return addresses.getOrDefault(hash,"");}
    public String refreshInstalled(String hash){refreshed.add(hash);return "incoming";}
}
