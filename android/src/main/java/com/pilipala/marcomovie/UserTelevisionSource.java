package com.pilipala.marcomovie;

import java.util.List;

/** The original public subscription explicitly supplied by this user's TV setup chat. */
final class UserTelevisionSource {
    static final String ADDRESS="https://raw.githubusercontent.com/RaycornM/TVbox-IPTV/main/Tivi.txt";
    static void addTo(List<LiveCatalog.Source> sources) {
        for(LiveCatalog.Source source:sources)if(ADDRESS.equals(source.url))return;
        LiveCatalog.Source source=new LiveCatalog.Source();
        source.name="央视·卫视·地方台（原订阅）";source.url=ADDRESS;source.origin=ADDRESS;
        source.headers.put("User-Agent",Cms.USER_AGENT);sources.add(0,source);
    }
    static boolean requiresExternalService(String value) {
        try {
            java.net.URI uri=new java.net.URI(value);String host=uri.getHost();
            return ("127.0.0.1".equals(host)||"localhost".equalsIgnoreCase(host)||"::1".equals(host)||"[::1]".equals(host))
                    &&uri.getPort()==35455&&uri.getPath()!=null&&uri.getPath().startsWith("/itv/");
        }catch(Exception invalid){return false;}
    }
}
