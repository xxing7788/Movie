package com.pilipala.marcomovie;
import java.util.*;import androidx.media3.common.C;
public final class ChunkedRangeBefore {
 static final String HEADER_CHUNKED_CLIENT="X-Movie-Chunked-Client";
        public static androidx.media3.datasource.DataSpec buildChunkSpec(
                androidx.media3.datasource.DataSpec template, long offset) {
            Map<String, String> reqHeaders = new LinkedHashMap<>(template.httpRequestHeaders);
            reqHeaders.put(HEADER_CHUNKED_CLIENT, "1");
            reqHeaders.put("Range", "bytes=" + offset + "-");
            return template.buildUpon()
                    .setPosition(offset)
                    .setLength(C.LENGTH_UNSET)
                    .setHttpRequestHeaders(reqHeaders)
                    .build();
        }

}
