package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Only loopback synthetic HTTP. Never uses account state, SMS or the real site. */
public final class GoldLoginRepairChecks {
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) throws Exception {
        Class<?> type = GoldLoginServer.class;
        Method serializer;
        boolean legacy = false;
        try { serializer = type.getDeclaredMethod("requestBody", String.class); }
        catch (NoSuchMethodException old) {
            serializer = type.getDeclaredMethod("wrap", String.class, String.class);
            legacy = true;
        }
        serializer.setAccessible(true);
        String[] keys = {"dto", "macUserLoginDto"};
        for (String key : keys) {
            JSONObject input = new JSONObject().put("mobile", "00000000000")
                    .put("countryCode", "CN").put("code", "000000")
                    .put("captchaOutput", "fixture-output").put("passToken", "fixture-pass");
            String value = (String) (legacy ? serializer.invoke(null, input.toString(), key)
                    : serializer.invoke(null, input.toString()));
            JSONObject wire = new JSONObject(value);
            check(wire.optString("mobile").equals("00000000000") && !wire.has(key),
                    "flat wire body without " + key + " envelope");
            check(wire.optString("captchaOutput").equals("fixture-output"), "proof preserved");
        }
        Field page = type.getDeclaredField("PAGE");
        page.setAccessible(true);
        Files.write(Paths.get(args[0], "login-page.html"),
                ((String) page.get(null)).getBytes(StandardCharsets.UTF_8));
        Method request = GoldEngine.class.getDeclaredMethod("request", String.class,
                String.class, String.class, Map.class);
        request.setAccessible(true);
        AtomicInteger received = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixture", exchange -> {
            received.incrementAndGet();
            byte[] data = "{\"code\":429,\"msg\":\"fixture rejection\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/fixture";
            for (String method : new String[] {"POST", "GET"}) {
                received.set(0);
                try {
                    request.invoke(null, url, method, "POST".equals(method) ? "{}" : null,
                            Collections.singletonMap("Content-Type", "application/json"));
                    throw new AssertionError("fixture must reject");
                } catch (InvocationTargetException expected) {
                    check(expected.getCause().getMessage().contains("fixture rejection"),
                            method + " retains server error");
                }
                check(received.get() == ("POST".equals(method) ? 1 : 2),
                        method + " retry count is safe");
            }
        } finally { server.stop(0); }
        System.out.println("ALL PASS GoldLoginRepairChecks; no real site/SMS/device access");
    }
}
