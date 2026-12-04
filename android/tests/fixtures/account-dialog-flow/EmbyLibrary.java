package com.pilipala.emby;
import org.json.*;
public class EmbyLibrary {
    public static final String PREFIX="emby://account/";
    public static JSONObject login(String a,String n,String p,String d)throws Exception{
        com.pilipala.marcomovie.AccountDialogFlowChecks.providerRequest();
        return new JSONObject().put("token","fake-session").put("user","fake-user").put("device",d).put("base",a);
    }
    public static String accountKey(JSONObject session){return "stable-fake-id";}
}
