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
package com.growingio.android.hybrid;

import android.annotation.SuppressLint;
import android.os.Build;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import com.growingio.android.hybrid.x5.X5WebViewSupport;
import com.growingio.android.sdk.track.log.Logger;
import com.growingio.android.sdk.track.utils.ClassExistHelper;
import com.growingio.android.sdk.track.utils.ReflectUtil;
import com.uc.webview.export.internal.android.WebViewAndroid;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

abstract class SuperWebView<T extends View> {
    private static final String TAG = "SuperWebView";
    private static volatile Class<? extends View> sX5WebViewClass;

    private final T mRealWebView;

    protected SuperWebView(T realWebView) {
        mRealWebView = realWebView;
    }

    public T getRealWebView() {
        return mRealWebView;
    }

    public void getLocationOnScreen(int[] outLocation) {
        getRealWebView().getLocationOnScreen(outLocation);
    }

    public int getHeight() {
        return getRealWebView().getHeight();
    }

    public int getWidth() {
        return getRealWebView().getWidth();
    }

    public abstract void setJavaScriptEnabled(boolean flag);

    public abstract void addJavascriptInterface(Object obj, String interfaceName);

    public abstract void evaluateJavascript(String script, ValueCallback<String> resultCallback);

    public abstract void wrapperWebChromeClient(WebViewJavascriptBridgeConfiguration bridgeConfiguration);

    public boolean hasAddJavaScripted() {
        return mRealWebView.getTag(R.id.growing_tracker_has_add_java_script) != null;
    }

    public void setAddJavaScript() {
        mRealWebView.setTag(R.id.growing_tracker_has_add_java_script, new Object());
    }

    public static SuperWebView<WebView> make(WebView webView) {
        return new SystemWebView(webView);
    }

    public static SuperWebView<View> makeX5(View webView) {
        return new X5WebView(webView);
    }

    public static SuperWebView<com.uc.webview.export.WebView> makeUC(com.uc.webview.export.WebView webView) {
        return new UCWebView(webView);
    }

    /**
     * Enable X5 WebView support if hybrid-x5 and the X5 sdk are present. Called when the hybrid module is registered.
     */
    static void setupX5WebView() {
        try {
            Class<? extends View> x5WebViewClass = X5WebViewSupport.webViewClass();
            if (x5WebViewClass != null) {
                sX5WebViewClass = x5WebViewClass;
                ClassExistHelper.registerWebViewClass(x5WebViewClass);
            }
        } catch (NoClassDefFoundError e) {
            Logger.e(TAG, "hybrid-x5 is missing, X5 WebView is disabled. Replace hybrid-x5 with hybrid-x5-no-op instead of excluding it.", e);
        }
    }

    static boolean instanceOfX5WebView(Object view) {
        Class<? extends View> x5WebViewClass = sX5WebViewClass;
        return x5WebViewClass != null && x5WebViewClass.isInstance(view);
    }

    /**
     * Wrap a supported WebView, return null if the view is not supported.
     */
    static SuperWebView<? extends View> wrap(Object view) {
        if (view instanceof WebView) {
            return make((WebView) view);
        }
        if (instanceOfX5WebView(view)) {
            return makeX5((View) view);
        }
        if (ClassExistHelper.instanceOfUcWebView(view)) {
            return makeUC((com.uc.webview.export.WebView) view);
        }
        return null;
    }

    protected WebChromeClient getWebChromeClientReflect(WebView webView) {
        try {
            Object provider = ReflectUtil.getFieldRecursive("mProvider", webView);
            if (provider == null) return null;
            Method providerChromeClientMethod = ReflectUtil.getMethod(provider.getClass(), "getWebChromeClient");
            if (providerChromeClientMethod != null) {
                return (WebChromeClient) providerChromeClientMethod.invoke(provider);
            }
        } catch (NoSuchFieldException ignored) {
        } catch (NoSuchMethodException ignored) {
        } catch (InvocationTargetException ignored) {
        } catch (IllegalAccessException ignored) {
        } catch (ClassCastException ignored) {
        }

        return null;
    }

    protected void setWebChromeClientAvoidThreadCheck(WebView webView, WebChromeClient client) {
        try {
            Object provider = ReflectUtil.getFieldRecursive("mProvider", webView);
            if (provider != null) {
                Method method = ReflectUtil.getMethod(provider.getClass(), "setWebChromeClient", WebChromeClient.class);
                if (method != null) {
                    method.invoke(provider, client);
                    return;
                }
            }
        } catch (NoSuchFieldException ignored) {
        } catch (NoSuchMethodException ignored) {
        } catch (InvocationTargetException ignored) {
        } catch (IllegalAccessException ignored) {
        } catch (ClassCastException ignored) {
        }

        try {
            webView.setWebChromeClient(client);
        } catch (Exception e) {
            Logger.e("SystemWebView", "setDelegateWebChromeClient failed: " + e);
        }
    }

    private static class SystemWebView extends SuperWebView<WebView> {

        protected SystemWebView(WebView realWebView) {
            super(realWebView);
        }

        @Override
        public void setJavaScriptEnabled(boolean flag) {
            getRealWebView().getSettings().setJavaScriptEnabled(flag);
        }

        @SuppressLint("JavascriptInterface")
        @Override
        public void addJavascriptInterface(Object obj, String interfaceName) {
            getRealWebView().addJavascriptInterface(obj, interfaceName);
        }


        @Override
        public void evaluateJavascript(String script, ValueCallback<String> resultCallback) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                getRealWebView().evaluateJavascript(script, resultCallback);
            }
        }


        @SuppressLint("WebViewApiAvailability")
        @Override
        public void wrapperWebChromeClient(WebViewJavascriptBridgeConfiguration bridgeConfiguration) {
            WebView webView = getRealWebView();
            if (webView == null) return;

            WebChromeClient existChromeClient;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                existChromeClient = webView.getWebChromeClient();
            } else {
                existChromeClient = getWebChromeClientReflect(webView);
            }
            if (existChromeClient instanceof WebChromeClientDelegate) {
                Logger.d("SystemWebView", "setWebChromeClient: existChromeClient is WebChromeClientDelegate");
                return;
            }

            WebChromeClientDelegate delegateClient = new WebChromeClientDelegate(
                    existChromeClient == null ? new WebChromeClient() : existChromeClient,
                    bridgeConfiguration);
            setWebChromeClientAvoidThreadCheck(webView, delegateClient);
        }
    }

    private static final class X5WebView extends SuperWebView<View> {
        private static final String JS_SDK_ID = "_growing_js_sdk";
        private static final String JS_SDK_SRC = "https://assets.giocdn.com/sdk/webjs/gdp-full.js";

        protected X5WebView(View realWebView) {
            super(realWebView);
        }

        @Override
        public void setJavaScriptEnabled(boolean flag) {
            X5WebViewSupport.setJavaScriptEnabled(getRealWebView(), flag);
        }

        @Override
        public void addJavascriptInterface(Object obj, String interfaceName) {
            X5WebViewSupport.addJavascriptInterface(getRealWebView(), obj, interfaceName);
        }

        @Override
        public void evaluateJavascript(String script, ValueCallback<String> resultCallback) {
            X5WebViewSupport.evaluateJavascript(getRealWebView(), script, resultCallback);
        }

        @Override
        public void wrapperWebChromeClient(WebViewJavascriptBridgeConfiguration bridgeConfiguration) {
            X5WebViewSupport.wrapWebChromeClient(getRealWebView(), bridgeConfiguration.injectScriptFile(JS_SDK_ID, JS_SDK_SRC));
        }
    }

    private static final class UCWebView extends SuperWebView<com.uc.webview.export.WebView> {

        protected UCWebView(com.uc.webview.export.WebView realWebView) {
            super(realWebView);
        }

        @Override
        public void setJavaScriptEnabled(boolean flag) {
            getRealWebView().getSettings().setJavaScriptEnabled(flag);
        }

        @Override
        public void addJavascriptInterface(Object obj, String interfaceName) {
            getRealWebView().addJavascriptInterface(obj, interfaceName);
        }

        @Override
        public void evaluateJavascript(String script, final ValueCallback<String> resultCallback) {
            getRealWebView().evaluateJavascript(script, resultCallback);
        }

        @SuppressLint("WebViewApiAvailability")
        @Override
        public void wrapperWebChromeClient(WebViewJavascriptBridgeConfiguration bridgeConfiguration) {
            com.uc.webview.export.WebView ucWebView = getRealWebView();
            if (ucWebView == null || ucWebView.getCoreView() == null || !(ucWebView.getCoreView() instanceof WebViewAndroid)) {
                return;
            }
            WebView webView = (WebViewAndroid) (ucWebView.getCoreView());

            WebChromeClient existChromeClient;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                existChromeClient = webView.getWebChromeClient();
            } else {
                existChromeClient = getWebChromeClientReflect(webView);
            }
            if (existChromeClient instanceof WebChromeClientDelegate) {
                Logger.d("SystemWebView", "setWebChromeClient: existChromeClient is WebChromeClientDelegate");
                return;
            }

            WebChromeClientDelegate delegateClient = new WebChromeClientDelegate(
                    existChromeClient == null ? new WebChromeClient() : existChromeClient,
                    bridgeConfiguration);
            setWebChromeClientAvoidThreadCheck(webView, delegateClient);
        }
    }
}
