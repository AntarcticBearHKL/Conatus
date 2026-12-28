package com.conatus.launcher;

import android.app.Application;

public final class ConatusApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Fonts.init(this);
        ProviderStore.init(this);
        PhotoLibrary.get(this).start();
    }
}
