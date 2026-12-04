// Copyright (C) 2026 Pilipala
// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import java.io.IOException;
import org.json.JSONObject;

/** Edition-bound metadata shared by the Android updater and offline behavior checks. */
class UpdateRelease {
    final int code, minSdk;
    final long size;
    final String version, url, sha, notes;
    final boolean preview;
    final String[] downloads;

    UpdateRelease(JSONObject data, String channel, boolean mobile) throws Exception {
        if (data.getInt("schema") != 1) throw new IOException("Unsupported feed");
        if (!data.has("platform")) throw new IOException("更新信息缺少安装版本类型");
        if (!UpdatePolicy.platform(mobile).equals(data.getString("platform")))
            throw new IOException("更新信息与安装版本不匹配");
        // This fork has explicit per-edition feeds; never reinterpret legacy roots.
        JSONObject artifact = data;
        code = artifact.getInt("versionCode");
        version = artifact.getString("versionName");
        minSdk = artifact.getInt("minSdk");
        size = artifact.getLong("size");
        url = artifact.getString("url");
        sha = artifact.getString("sha256");
        preview = artifact.getBoolean("prerelease");
        notes = artifact.optString("notes", "");
        UpdatePolicy.validate(code, version, minSdk, size, sha, url, preview, channel, mobile);
        downloads =
                UpdatePolicy.downloads(version, mobile, url, artifact.optString("githubUrl", ""));
        if (notes.length() > 8000) throw new IOException("Notes too long");
    }
}
