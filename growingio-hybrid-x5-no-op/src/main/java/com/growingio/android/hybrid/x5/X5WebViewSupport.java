/*
 *  Copyright (C) 2026 Beijing Yishu Technology Co., Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package com.growingio.android.hybrid.x5;

import android.view.View;
import android.webkit.ValueCallback;

/**
 * Empty replacement of hybrid-x5's X5WebViewSupport, contains no X5 references.
 * <p>
 * The signatures must be the same as hybrid-x5, X5 WebView is not supported when using this artifact.
 */
public final class X5WebViewSupport {

    private X5WebViewSupport() {
    }

    public static Class<? extends View> webViewClass() {
        return null;
    }

    public static void setJavaScriptEnabled(View webView, boolean enabled) {
    }

    public static void addJavascriptInterface(View webView, Object obj, String interfaceName) {
    }

    public static void evaluateJavascript(View webView, String script, ValueCallback<String> resultCallback) {
    }

    public static void wrapWebChromeClient(View webView, String injectScript) {
    }
}
