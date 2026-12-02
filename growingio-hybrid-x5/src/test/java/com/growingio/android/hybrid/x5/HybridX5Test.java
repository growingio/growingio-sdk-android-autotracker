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

import android.app.Activity;
import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import com.google.common.truth.Truth;
import com.growingio.android.sdk.autotrack.Autotracker;
import com.growingio.android.sdk.autotrack.inject.X5WebViewInjector;
import com.tencent.smtt.sdk.WebView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.HashMap;

@Config(manifest = Config.NONE, sdk = 23)
@RunWith(RobolectricTestRunner.class)
public class HybridX5Test {

    Application application = ApplicationProvider.getApplicationContext();

    @Before
    public void setup() {
        new Autotracker(application);
    }

    @Test
    public void x5WebViewSupportTest() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        WebView x5WebView = new WebView(activity);
        Truth.assertThat(X5WebViewSupport.webViewClass()).isEqualTo(WebView.class);

        X5WebViewSupport.setJavaScriptEnabled(x5WebView, true);
        X5WebViewSupport.addJavascriptInterface(x5WebView, new Object(), "GrowingWebViewJavascriptBridge");
        X5WebViewSupport.evaluateJavascript(x5WebView, "javascript:void(0)", null);
        X5WebViewSupport.wrapWebChromeClient(x5WebView, "javascript:void(0)");
        X5WebViewSupport.wrapWebChromeClient(x5WebView, "javascript:void(0)");
    }

    @Test
    public void x5WebViewInjectorTest() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        WebView x5WebView = new WebView(activity);
        X5WebViewInjector.x5WebViewLoadUrl(x5WebView, "https://www.growingio.com/");
        X5WebViewInjector.x5WebViewLoadUrl(x5WebView, "https://www.growingio.com/", new HashMap<>());
        X5WebViewInjector.x5WebViewLoadData(x5WebView, "<html></html>", "text", "UTF8");
        X5WebViewInjector.x5WebViewLoadDataWithBaseURL(x5WebView, "https://www.growingio.com/", "<p>", "text", "UTF8", "https://www.growingio.com/");
        X5WebViewInjector.x5WebViewPostUrl(x5WebView, "https://www.growingio.com/", null);
    }
}
