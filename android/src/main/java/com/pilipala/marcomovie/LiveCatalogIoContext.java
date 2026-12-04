package com.pilipala.marcomovie;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;

/** Application-backed IO context with captured Activity directory overrides.
 * MainActivity's private-space files/cache paths must not disappear merely
 * because background loaders stop retaining its window/context. */
final class LiveCatalogIoContext extends ContextWrapper {
    private final File files, cache;
    LiveCatalogIoContext(Context application,File files,File cache){super(application);this.files=files;this.cache=cache;}
    @Override public File getFilesDir(){return files;}
    @Override public File getCacheDir(){return cache;}
}
