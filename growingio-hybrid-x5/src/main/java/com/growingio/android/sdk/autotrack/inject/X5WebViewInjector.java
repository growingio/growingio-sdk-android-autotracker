/*
 * Copyright (C) 2023 Beijing Yishu Technology Co., Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.growingio.android.sdk.autotrack.inject;


import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.log.Logger;
import com.tencent.smtt.sdk.WebView;

import java.util.Map;

/**
 * Only called by code instrumented by the autotracker plugin, so autotracker-core is always present at runtime.
 * The class name and method signatures must not change, they are referenced by instrumented code.
 */
public class X5WebViewInjector {
    private static final String TAG = "X5WebViewInjector";

    private static void bridgeForWebView(WebView view) {
        if (!TrackerContext.initializedSuccessfully()) {
            Logger.e(TAG, "Autotracker do not initialized successfully");
            return;
        }

        InjectorProvider.get().bridgeForWebView(view);
    }

    private X5WebViewInjector() {
    }

    public static void x5WebViewLoadUrl(WebView webView, String url) {
        Logger.d(TAG, "x5WebViewLoadUrl: webView = " + webView.getClass().getName() + ", url = " + url);
        bridgeForWebView(webView);
    }

    public static void x5WebViewLoadUrl(WebView webView, String url, Map<String, String> additionalHttpHeaders) {
        Logger.d(TAG, "x5WebViewLoadUrl: webView = " + webView.getClass().getName() + ", url = " + url + ", additionalHttpHeaders = " + additionalHttpHeaders);
        bridgeForWebView(webView);
    }

    public static void x5WebViewLoadData(WebView webView, String data, String mimeType, String encoding) {
        Logger.d(TAG, "x5WebViewLoadData: webView = " + webView.getClass().getName());
        bridgeForWebView(webView);
    }

    public static void x5WebViewLoadDataWithBaseURL(WebView webView, String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
        Logger.d(TAG, "x5WebViewLoadDataWithBaseURL: webView = " + webView.getClass().getName());
        bridgeForWebView(webView);
    }

    public static void x5WebViewPostUrl(WebView webView, String url, byte[] postData) {
        Logger.d(TAG, "x5WebViewPostUrl: webView = " + webView.getClass().getName());
        bridgeForWebView(webView);
    }
}
