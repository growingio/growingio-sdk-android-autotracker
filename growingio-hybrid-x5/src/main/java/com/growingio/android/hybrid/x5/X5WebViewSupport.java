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

import com.growingio.android.sdk.track.log.Logger;
import com.growingio.android.sdk.track.utils.ClassExistHelper;
import com.tencent.smtt.sdk.WebChromeClient;
import com.tencent.smtt.sdk.WebView;

/**
 * X5 WebView operations used by the hybrid module.
 * <p>
 * hybrid-x5-no-op provides the same class with empty implementations, the two artifacts must keep the same signatures.
 */
public final class X5WebViewSupport {
    private static final String TAG = "X5WebViewSupport";
    private static final boolean HAS_X5_WEBVIEW = ClassExistHelper.hasClass("com.tencent.smtt.sdk.WebView");

    private X5WebViewSupport() {
    }

    /**
     * @return X5 WebView class, or null if the app does not include the X5 sdk.
     */
    public static Class<? extends View> webViewClass() {
        return HAS_X5_WEBVIEW ? WebView.class : null;
    }

    public static void setJavaScriptEnabled(View webView, boolean enabled) {
        ((WebView) webView).getSettings().setJavaScriptEnabled(enabled);
    }

    public static void addJavascriptInterface(View webView, Object obj, String interfaceName) {
        ((WebView) webView).addJavascriptInterface(obj, interfaceName);
    }

    public static void evaluateJavascript(View webView, String script, final android.webkit.ValueCallback<String> resultCallback) {
        ((WebView) webView).evaluateJavascript(script, new com.tencent.smtt.sdk.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String s) {
                if (resultCallback != null) {
                    resultCallback.onReceiveValue(s);
                }
            }
        });
    }

    public static void wrapWebChromeClient(View webView, String injectScript) {
        WebView x5WebView = (WebView) webView;
        WebChromeClient existChromeClient = x5WebView.getWebChromeClient();
        if (existChromeClient instanceof WebChromeClientX5Delegate) {
            Logger.d(TAG, "setWebChromeClient: existChromeClient is WebChromeClientX5Delegate");
            return;
        }
        WebChromeClientX5Delegate delegateClient = new WebChromeClientX5Delegate(
                existChromeClient == null ? new WebChromeClient() : existChromeClient,
                injectScript);
        x5WebView.setWebChromeClient(delegateClient);
    }
}
