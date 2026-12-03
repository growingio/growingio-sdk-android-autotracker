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


import android.app.Application;
import android.webkit.WebView;

import androidx.test.core.app.ApplicationProvider;

import com.google.common.truth.Truth;
import com.google.common.util.concurrent.Uninterruptibles;
import com.growingio.android.sdk.CoreConfiguration;
import com.growingio.android.sdk.Tracker;
import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.events.hybrid.HybridCustomEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridPageEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridViewElementEvent;
import com.growingio.android.sdk.track.events.ConversionVariablesEvent;
import com.growingio.android.sdk.track.events.LoginUserAttributesEvent;
import com.growingio.android.sdk.track.events.VisitorAttributesEvent;
import com.growingio.android.sdk.track.listener.Callback;
import com.growingio.android.sdk.track.providers.ConfigurationProvider;
import com.growingio.android.sdk.track.providers.EventBuilderProvider;
import com.growingio.android.sdk.track.providers.ForceLoginProvider;
import com.growingio.android.sdk.track.providers.TrackerLifecycleProviderFactory;
import com.growingio.android.sdk.track.providers.UserInfoProvider;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.HashMap;
import java.util.concurrent.TimeUnit;

@Config(manifest = Config.NONE, sdk = 23)
@RunWith(RobolectricTestRunner.class)
public class HybridTest {

    Application application = ApplicationProvider.getApplicationContext();
    private TrackerContext context;

    @Before
    public void setup() {
        TrackerLifecycleProviderFactory.create().createConfigurationProviderWithConfig(new CoreConfiguration("HybridTest", "growingio://Hybrid"), new HashMap<>());
        Tracker tracker = new Tracker(application);
        tracker.registerComponent(new HybridLibraryGioModule());
        context = tracker.getContext();
    }


    @Test
    public void transformTest() {
        HybridTransformerImp hybridTransformerImp = new HybridTransformerImp();

        String customJson = "{\"eventType\":\"CUSTOM\",\"query\":\"something\",\"domain\":\"growingio.com\",\"path\":\"/webview/button/\",\"referralPage\":\"/home/product/\",\"eventName\":\"test event\",\"pageShowTimestamp\":12345678,\"attributes\":{\"grow_index\":\"苹果\",\"grow_click\":14}}";
        HybridCustomEvent customEvent = (HybridCustomEvent) hybridTransformerImp.transform(customJson).build();
        Truth.assertThat(customEvent.getQuery()).isEqualTo("something");
        Truth.assertThat(customEvent.getReferralPage()).isEqualTo("/home/product/");
        Truth.assertThat(EventBuilderProvider.toJson(customEvent).toString()).contains("test event");
        Truth.assertThat(EventBuilderProvider.toJson(customEvent).optString("referralPage")).isEqualTo("/home/product/");
        Truth.assertThat(customEvent.getAttributes().size()).isEqualTo(2);

        String userAttrJson = "{\"eventType\":\"LOGIN_USER_ATTRIBUTES\",\"attributes\":{\"grow_index\":\"苹果\",\"grow_click\":14}}";
        LoginUserAttributesEvent userAttrEvent = (LoginUserAttributesEvent) hybridTransformerImp.transform(userAttrJson).build();
        Truth.assertThat(userAttrEvent.getAttributes().size()).isEqualTo(2);

        String visitAttrJson = "{\"eventType\":\"VISITOR_ATTRIBUTES\",\"attributes\":{\"grow_index\":\"苹果\",\"grow_click\":14}}";
        VisitorAttributesEvent visitAttrEvent = (VisitorAttributesEvent) hybridTransformerImp.transform(visitAttrJson).build();
        Truth.assertThat(visitAttrEvent.getAttributes().size()).isEqualTo(2);

        String converAttrJson = "{\"eventType\":\"CONVERSION_VARIABLES\",\"attributes\":{\"grow_index\":\"苹果\",\"grow_click\":14}}";
        ConversionVariablesEvent converAttrEvent = (ConversionVariablesEvent) hybridTransformerImp.transform(converAttrJson).build();
        Truth.assertThat(converAttrEvent.getAttributes().size()).isEqualTo(2);

        String formJson = "{\"eventType\":\"FORM_SUBMIT\",\"hyperlink\":\"www.growingio.com\",\"domain\":\"growingio.com\",\"query\":\"something\",\"index\":1,\"textValue\":\"test\",\"xpath\":\"/webview/user/cpacm\",\"path\":\"urlscheme\",\"pageShowTimestamp\":1234567890}";
        HybridViewElementEvent postEvent = (HybridViewElementEvent) hybridTransformerImp.transform(formJson).build();
        Truth.assertThat(postEvent.getQuery()).isEqualTo("something");
        Truth.assertThat(postEvent.getTextValue()).isEqualTo("test");

        String viewChangeJson = "{\"eventType\":\"VIEW_CHANGE\",\"hyperlink\":\"www.growingio.com\",\"domain\":\"growingio.com\",\"query\":\"something\",\"index\":1,\"textValue\":\"test\",\"xpath\":\"/webview/user/cpacm\",\"path\":\"urlscheme\",\"pageShowTimestamp\":1234567890}";
        HybridViewElementEvent viewChangeEvent = (HybridViewElementEvent) hybridTransformerImp.transform(viewChangeJson).build();
        Truth.assertThat(viewChangeEvent.getHyperlink()).isEqualTo("www.growingio.com");
        Truth.assertThat(viewChangeEvent.getXpath()).isEqualTo("/webview/user/cpacm");

        String viewClickJson = "{\"eventType\":\"VIEW_CLICK\",\"hyperlink\":\"www.growingio.com\",\"domain\":\"growingio.com\",\"query\":\"something\",\"index\":1,\"textValue\":\"test\",\"xpath\":\"/webview/user/cpacm\",\"path\":\"urlscheme\",\"pageShowTimestamp\":1234567890}";
        HybridViewElementEvent viewClickEvent = (HybridViewElementEvent) hybridTransformerImp.transform(viewClickJson).build();
        Truth.assertThat(viewClickEvent.getIndex()).isEqualTo(1);
        Truth.assertThat(viewClickEvent.getPath()).isEqualTo("urlscheme");

        String pageJson = "{\"eventType\":\"PAGE\",\"domain\":\"growingio.com\",\"protocolType\":\"webview\",\"query\":\"something\",\"index\":1,\"textValue\":\"test\",\"path\":\"urlscheme\",\"referralPage\":\"/home/product/\",\"timestamp\":123456789,\"title\":\"this is a test page.\"}";
        HybridPageEvent pageEvent = (HybridPageEvent) hybridTransformerImp.transform(pageJson).build();
        Truth.assertThat(pageEvent.getProtocolType()).isEqualTo("webview");
        Truth.assertThat(pageEvent.getQuery()).isEqualTo("something");
    }

    @Test
    public void transformCustomEventWithEmptyReferralPage() {
        HybridTransformerImp hybridTransformerImp = new HybridTransformerImp();
        String customJson = "{\"eventType\":\"CUSTOM\",\"path\":\"/current\",\"referralPage\":\"\",\"eventName\":\"test event\"}";
        HybridCustomEvent event = (HybridCustomEvent) hybridTransformerImp.transform(customJson).build();

        Truth.assertThat(event.getPath()).isEqualTo("/current");
        Truth.assertThat(event.getReferralPage()).isEmpty();
        Truth.assertThat(EventBuilderProvider.toJson(event).has("referralPage")).isFalse();
    }

    @Test
    public void providerTest() {
        RobolectricActivity activity = Robolectric.buildActivity(RobolectricActivity.class).create().get();
        WebView webView = new WebView(activity);
        SuperWebView<WebView> superWebView = SuperWebView.make(webView);
        OnDomChangedListener testListener = () -> {
        };
        HybridBridgeProvider hybridBridgeProvider = context.getProvider(HybridBridgeProvider.class);

        hybridBridgeProvider.registerDomChangedListener(testListener);
        hybridBridgeProvider.unregisterDomChangedListener(testListener);
        hybridBridgeProvider.bridgeForWebView(superWebView);
        hybridBridgeProvider.getWebViewDomTree(superWebView, new Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject result) {
                System.out.println(result);
                Truth.assertThat(result).isNotNull();
            }

            @Override
            public void onFailed() {
                System.out.println("onFailed");
            }
        });
    }

    @Test
    public void bridgeInterfaceTest() {
        HybridBridgeProvider hybridBridgeProvider = context.getProvider(HybridBridgeProvider.class);
        UserInfoProvider userInfoProvider = context.getUserInfoProvider();
        ConfigurationProvider configurationProvider = context.getConfigurationProvider();

        WebViewJavascriptBridgeConfiguration configuration = new WebViewJavascriptBridgeConfiguration("test", "test", "test", "test", "test", "test", 23);
        WebViewBridgeJavascriptInterface webInterface = new WebViewBridgeJavascriptInterface(configuration, hybridBridgeProvider, context);
        webInterface.setNativeUserId("cpacm");
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("cpacm");
        webInterface.clearNativeUserId();
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("");

        configurationProvider.core().setIdMappingEnabled(true);
        webInterface.setNativeUserIdAndUserKey("cpacm", "email");
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("cpacm");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEqualTo("email");

        webInterface.clearNativeUserIdAndUserKey();
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEqualTo("");
        configurationProvider.core().setIdMappingEnabled(false);

        String testJson = "{\"eventType\":\"LOGIN_USER_ATTRIBUTES\",\"attributes\":{\"grow_index\":\"苹果\",\"grow_click\":14}}";
        webInterface.dispatchEvent(testJson);
        Truth.assertThat(webInterface.getConfiguration()).contains("23");

        // getNativeIdentity: logged out
        JSONObject anonymous = niceParse(webInterface.getNativeIdentity());
        Truth.assertThat(anonymous.optString("deviceId")).isNotEmpty();
        Truth.assertThat(anonymous.has("userId")).isFalse();
        Truth.assertThat(anonymous.has("userKey")).isFalse();
        Truth.assertThat(anonymous.has("isNewDevice")).isTrue();
        // dataCollectionEnabled 恒返回，反映当前开关状态
        Truth.assertThat(anonymous.optBoolean("dataCollectionEnabled", false)).isTrue();
        configurationProvider.core().setDataCollectionEnabled(false);
        Truth.assertThat(niceParse(webInterface.getNativeIdentity()).optBoolean("dataCollectionEnabled", true)).isFalse();
        configurationProvider.core().setDataCollectionEnabled(true);

        // getNativeIdentity: logged in with idMapping, values reflect the pull moment
        configurationProvider.core().setIdMappingEnabled(true);
        webInterface.setNativeUserIdAndUserKey("cpacm", "email");
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        JSONObject login = niceParse(webInterface.getNativeIdentity());
        Truth.assertThat(login.optString("userId")).isEqualTo("cpacm");
        Truth.assertThat(login.optString("userKey")).isEqualTo("email");
        Truth.assertThat(login.optString("deviceId")).isEqualTo(anonymous.optString("deviceId"));

        // getNativeIdentity: idMapping disabled drops userKey
        webInterface.clearNativeUserIdAndUserKey();
        configurationProvider.core().setIdMappingEnabled(false);
        webInterface.setNativeUserIdAndUserKey("cpacm", "email");
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
        JSONObject noMapping = niceParse(webInterface.getNativeIdentity());
        Truth.assertThat(noMapping.optString("userId")).isEqualTo("cpacm");
        Truth.assertThat(noMapping.has("userKey")).isFalse();
        webInterface.clearNativeUserIdAndUserKey();
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);

        configurationProvider.core().setForceLogin(true);
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("previous-visitor")).isTrue();
        forceLoginProvider.setup(context);
        JSONObject locked = niceParse(webInterface.getNativeIdentity());
        Truth.assertThat(locked.optString("deviceId")).isEqualTo("previous-visitor");
        Truth.assertThat(locked.optBoolean("dataCollectionEnabled", true)).isFalse();

        Truth.assertThat(forceLoginProvider.identify("visitor-hybrid")).isTrue();
        JSONObject unlocked = niceParse(webInterface.getNativeIdentity());
        Truth.assertThat(unlocked.optString("deviceId")).isEqualTo("visitor-hybrid");
        Truth.assertThat(unlocked.optBoolean("dataCollectionEnabled", false)).isTrue();

        configurationProvider.core().setDataCollectionEnabled(false);
        Truth.assertThat(niceParse(webInterface.getNativeIdentity()).optBoolean("dataCollectionEnabled", true)).isFalse();
        configurationProvider.core().setDataCollectionEnabled(true);
        context.getSharedPreferences("growing3_force_login", android.content.Context.MODE_PRIVATE).edit().clear().commit();
        forceLoginProvider.setup(context);
        configurationProvider.core().setForceLogin(false);
        webInterface.onDomChanged();

        Robolectric.flushForegroundThreadScheduler();
        Uninterruptibles.sleepUninterruptibly(1, TimeUnit.SECONDS);
    }


    private JSONObject niceParse(String json) {
        Truth.assertThat(json).isNotNull();
        try {
            return new JSONObject(json);
        } catch (JSONException e) {
            throw new AssertionError("getNativeIdentity returned invalid json: " + json, e);
        }
    }
}
