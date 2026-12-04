package com.pilipala.marcomovie;
import java.util.*;
/** Bounded local-prefix observations, not decoder/playback guarantees. Expire after seven days. */
final class UserTelevisionHealth {
    static final long CHECKED_AT=1795830693715L;
    private static final Set<String> PREFIX_VERIFIED=new HashSet<>(Arrays.asList(
        "03817b510854d7335d7af5cd4ddabe4a8129833b77cf8d34612dbdc6e112aaaa",
        "0796a646dc1a04631f82a83655abe174d15c456883ce8328129d231ea3363a29",
        "097e02e965b07ba3715894a5878749df1a6a5fb86ec914e6c2a3fdfe8b73b6a3",
        "0c21447733c1e54d1466abaec2e35d4f3f4fe6c7d102532ec8c62d8a84287a83",
        "0c72b109e7ced934f5a7eddea0e86ab0e0786d55572ab750f547e8c96343f7ee",
        "0ebc02ab3d53fc3f0b31883ff643cfe3a68dffc22f691ce1e8f87d7d9ea52f52",
        "181195d360b8b0dbf403e2da4d4e684de233a592a2f74434cf42ee5489d9dadf",
        "19c8c30f06b50e60e9dc2e45902ce87d3fc8c4b2511e337667b37d991f9fb58a",
        "1e5813d1326435983add4d06b60182fa2883be9125b19c4e7765382bfceab8fa",
        "25bfe7ae11ee684f1941dd2b09211d5205472b403b81a53b45a4994a9245d664",
        "29495c2e1a8781f50a2efcc4834ceac9bae972e4a6fb131ebe820bea194aa101",
        "2dd96b6ecc6e6cde65e16e40f5d2d089beacadac3adc0319d8e81c729b75064b",
        "307df7ff5c98751eb8b2e83048b26844e37aaf34d3c14547793fd87f7d3dd866",
        "363b7d6b752a8ecfcab67614b394f0bb822921d4ec657174a23291483962dbc6",
        "3857db4c74eafc00db9d498914883a51ebe311e8b13c3a57b67ff5591646b981",
        "3a8b16fdf4290f6627803fe4f7a6dad9766d111ae3ef9a8ad2c002f9f6ceb1ce",
        "430fad5ac5cf8af778e907c3120adcd26c374e2e692d8a3075846b8478da015c",
        "4472a0d52bf60382f27b9a0714d89bbe2bfefdac5c6336fe738be47a554baaac",
        "44a4f1992a9887993dbbc09991a57634590f423a2fdc91a050df7778418d91b7",
        "4bc436b7eaf17c67361bbcba8f9670b5e0a79ba1ec9cac46848ca209f5789772",
        "4f847f294071298a0299e5a78b9a80889b4339f7fcd6072dbf42accae40781ca",
        "5f08c93ca779baa7d99d5d458233527707ceeb7c375dc59d3fc480bb1919c7d2",
        "5fccaca794e51266e1da85737ad563053939af7dad0dd57d776e0850c0e49ec6",
        "81bb7fdc1b7e612f2278762f22acb7c634dd0cc5bceb50c5089b9aa70460a78b",
        "8dbf1fcb08ca285db16d243993070d53cb0d00183f9b398ed949f9ae2997d645",
        "8efc2a028c46a3fa79b6502d0c0e8456828f90e9821c066a9a8355650982143f",
        "966e482692413cd8de0929b1734d9b8b151eff2769d7e90fbe62cb03f404214b",
        "9e027a51c4e8defe838d63fff519dc966b91fcd014d08d1c5c3870d2a89a4c09",
        "a28ea4a059ae0239f36ab2c31f4bca7a558eaa4e78fe36d298a46b2345c2eb45",
        "a31de5f41483c3d3045ff3263106b55bb405a7636e6d50a04b7bc62f2f29f8a8",
        "a5f161c724413ef20c35179b9aa69c9b9d2ce2db59db9513c1b0c4f687fdd70c",
        "adccac904d6af5987ba290bb96585ca5a647258c931a1eba0c0164ef7347c01c",
        "ae3369ea089ead66c834af49b8249950da110ab662231f49ac4987e202cb7fb3",
        "af2cc5e6409b43d19f74ad190128258a3dbabe5afaed864a349c0b13a8fc44b4",
        "b50831a76c8e6c514699ad3c7dbf4daed71fed24a79e53caf3bdf86405f5ff67",
        "b9b2994b0f25d0ebb7ba77c1a8d2af0a0f78419efec52163719dc8153775c2d8",
        "c88f2f38177919959eb5f4bd806a53ba76a34321815de573ca4924d7a9c336f3",
        "c9178673cf04ff5aa5eb6274fdc9aee8cc52cbf4443278f04f15fd5885bcf101",
        "c91a6f0f37bcdb93eeda991bc04c86f7225d5b3ce72eb6439e0e737a89cd35ae",
        "c9b52aefe36658c6a1f5650e33954aeb7f8f0a7eb5787e0398b2fc8fc3986d50",
        "d5a2abf23b8ecb5fdd9733f9cd432c1cd6a2fb03b5d3f769e02e62ef9739cec4",
        "da339c96e6218be400f56a691c19311eedda33585c5ee275a226d459a5264562",
        "dc44cc8b047d05b3a6da6fefadbde088434815a21dc602f5635dc722d77d9037",
        "dc4886de85db03ee4957677413dbc7d991cd098c9b8226fe906756f2a04cfef2",
        "e330cae3c202ba423abc72365c80db9ff86af2580ce8486ca89d2f15572f8c02",
        "e78ab0b887581da061f00e7d045903048ef848ab719c31b04714605c781d9cb0",
        "f7a72db1697879e120ac94b909111003df1abf5cc63bc237653fe401a4acef7d",
        "f83c190f8bc52f947ee70d18538e7f19b9055c27c65a1a799a06d3e4faa676bd",
        "f9a3da70b56c6e611f0e62ae687952fff0651cf3714d65e3663f08230d5d3407",
        "fb854ea86546f47c344ab008caab3e2af1be1a6e730eacf12e471abfb3cb492b",
        "fb863aa0792f40e0ce4c5ddc7014d63aabefef1d3fa7832a260832f11a67af79"
    ));
    static boolean known(String url,long now) {
        if(now<CHECKED_AT||now-CHECKED_AT>7L*24*60*60*1000)return false;
        try {
            byte[] bytes=java.security.MessageDigest.getInstance("SHA-256").digest(url.getBytes("UTF-8"));
            StringBuilder key=new StringBuilder();for(byte b:bytes)key.append(String.format(Locale.US,"%02x",b&255));
            return PREFIX_VERIFIED.contains(key.toString());
        }catch(Exception invalid){return false;}
    }
    private static boolean suitable(String url,long now,boolean hasIpv6) {
        try {String host=new java.net.URI(url).getHost();if(!hasIpv6&&host!=null&&host.contains(":"))return false;}
        catch(Exception invalid){return false;}
        return known(url,now);
    }
    static void promote(LiveCatalog.Catalog catalog,long now,boolean hasIpv6) {
        for(LiveCatalog.Group group:catalog.groups)for(LiveCatalog.Channel channel:group.channels)
            Collections.sort(channel.streams,(a,b)->Boolean.compare(suitable(b.url,now,hasIpv6),suitable(a.url,now,hasIpv6)));
    }
}
