package com.pilipala.emby;
import org.json.*;
public final class EmbyLibrary {
    public static final String PREFIX="emby:",LIVE_CATALOG_PREFIX="embylive:";
    public static String parseLiveAccount(String value){return value.substring(LIVE_CATALOG_PREFIX.length());}
    public JSONArray liveChannels()throws Exception{return new JSONArray().put(new JSONObject().put("id","synthetic").put("name","Emby").put("url","http://127.0.0.1/live"));}
}
