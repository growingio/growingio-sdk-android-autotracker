/*
 * Copyright (C) 2026 Beijing Yishu Technology Co., Ltd.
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
package com.growingio.android.uniapp;

import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import com.google.common.truth.Truth;
import com.growingio.android.json.JsonDataFetcher;
import com.growingio.android.protobuf.EventV3Protocol;
import com.growingio.android.protobuf.ProtobufDataFetcher;
import com.growingio.android.sdk.CoreConfiguration;
import com.growingio.android.sdk.Tracker;
import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.TrackMainThread;
import com.growingio.android.sdk.track.events.AutotrackEventType;
import com.growingio.android.sdk.track.events.EventBuildInterceptor;
import com.growingio.android.sdk.track.events.LoginUserAttributesEvent;
import com.growingio.android.sdk.track.events.TrackEventType;
import com.growingio.android.sdk.track.events.base.BaseEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridCustomEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridPageEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridViewElementEvent;
import com.growingio.android.sdk.track.middleware.GEvent;
import com.growingio.android.sdk.track.middleware.format.EventByteArray;
import com.growingio.android.sdk.track.middleware.format.EventFormatData;
import com.growingio.android.sdk.track.providers.TrackerLifecycleProviderFactory;
import com.growingio.android.sdk.track.providers.UserInfoProvider;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@Config(manifest = Config.NONE, sdk = 23)
@RunWith(RobolectricTestRunner.class)
public class GrowingUniAppPluginTest {

    private static final String BRIDGE_EVENT = "__gio_unimp_bridge__";
    private static final String APP_ID_ALLOWED = "__UNI__834057E";
    private static final String APP_ID_READONLY = "__UNI__READONLY";
    private static final String APP_ID_UNLISTED = "__UNI__UNLISTED";

    private Application application;
    private Tracker tracker;
    private TrackerContext context;
    private List<BaseEvent> capturedEvents;

    @Before
    public void setUp() {
        GrowingUniAppPlugin.configure(null);
        application = ApplicationProvider.getApplicationContext();
        capturedEvents = new CopyOnWriteArrayList<>();

        CoreConfiguration coreConfig = new CoreConfiguration("UniAppTest", "growingio://uniapp")
                .setDataSourceId("test-datasource")
                .setDataCollectionEnabled(true)
                .setIdMappingEnabled(false);
        TrackerLifecycleProviderFactory.create().createConfigurationProviderWithConfig(coreConfig, new HashMap<>());
        tracker = new Tracker(application);
        tracker.registerComponent(new UniAppLibraryGioModule());
        context = tracker.getContext();

        drainTrackMainThread();
        capturedEvents.clear();

        context.getEventBuilderProvider().addEventBuildInterceptor(new EventBuildInterceptor() {
            @Override
            public void eventWillBuild(BaseEvent.BaseBuilder<?> eventBuilder) {
            }

            @Override
            public void eventDidBuild(GEvent event) {
                if (event instanceof BaseEvent) {
                    capturedEvents.add((BaseEvent) event);
                }
            }
        });
    }

    @After
    public void tearDown() {
        GrowingUniAppPlugin.configure(null);
        if (tracker != null) {
            if (TrackerContext.initializedSuccessfully()) {
                UserInfoProvider userInfoProvider = context.getUserInfoProvider();
                TrackMainThread.trackMain().postActionToTrackMain(() -> userInfoProvider.setLoginUserId(null, null));
                drainTrackMainThread();
            }
            tracker.shutdown();
            tracker = null;
        }
    }

    @Test
    public void dropsEventsWhenUnconfiguredOrNotWhitelistedOrWrongEventName() throws Exception {
        String pageEnvelope = envelopeJson("dispatchEvent", pageEventJson("/pages/home").toString());

        // 1. Default empty whitelist drops everything
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, pageEnvelope);
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();

        // 2. Configure with a mutable map and mutate it afterwards to verify defensive copy
        Map<String, Boolean> permissions = new HashMap<>();
        permissions.put(APP_ID_ALLOWED, false);
        GrowingUniAppPlugin.configure(permissions);
        permissions.put(APP_ID_UNLISTED, true);
        permissions.put(APP_ID_ALLOWED, true);

        // Unlisted appId added after configure must still be dropped
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_UNLISTED, BRIDGE_EVENT, pageEnvelope);
        // Empty / null appId must be dropped
        GrowingUniAppPlugin.onUniMPEvent("", BRIDGE_EVENT, pageEnvelope);
        GrowingUniAppPlugin.onUniMPEvent(null, BRIDGE_EVENT, pageEnvelope);
        // Wrong event name must be dropped
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, "other_event", pageEnvelope);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, null, pageEnvelope);
        // Identity write mutated to true in external map must NOT take effect
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "mutated-user"));
        drainTrackMainThread();

        Truth.assertThat(capturedEvents).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEmpty();

        // 3. configure(null) clears whitelist
        GrowingUniAppPlugin.configure(null);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, pageEnvelope);
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
    }

    @Test
    public void dropsEventsWhenSdkUninitializedOrDataCollectionDisabled() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));
        context.getConfigurationProvider().core().setIdMappingEnabled(true);
        String pageEnvelope = envelopeJson("dispatchEvent", pageEventJson("/pages/home").toString());

        // Data collection disabled drops dispatchEvent (including LOGIN_USER_ATTRIBUTES),
        // but still allows identity instructions (setNativeUserId / setNativeUserIdAndUserKey / clearNativeUserId)
        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, pageEnvelope);
        JSONObject userAttrEvent = new JSONObject();
        userAttrEvent.put("eventType", TrackEventType.LOGIN_USER_ATTRIBUTES);
        userAttrEvent.put("timestamp", 1700000000500L);
        JSONObject attrs = new JSONObject();
        attrs.put("vip", "gold");
        userAttrEvent.put("attributes", attrs);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", userAttrEvent.toString()));

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "paused-user"));
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("paused-user");

        JSONObject idAndKey = new JSONObject();
        idAndKey.put("userId", "paused-user-2");
        idAndKey.put("userKey", "phone");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", idAndKey.toString()));
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("paused-user-2");
        Truth.assertThat(context.getUserInfoProvider().getLoginUserKey()).isEqualTo("phone");

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("clearNativeUserId", ""));
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserKey()).isEmpty();

        // Re-enable data collection -> dispatchEvent works again
        context.getConfigurationProvider().core().setDataCollectionEnabled(true);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, pageEnvelope);
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).hasSize(1);

        // Shut down SDK -> TrackerContext.initializedSuccessfully() is false -> silently drops both events and identity writes
        capturedEvents.clear();
        tracker.shutdown();
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, pageEnvelope);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "after-shutdown"));
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
    }

    @Test
    public void allowIdentityWriteFalseBlocksIdentityAndLoginUserAttributes() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_READONLY, false));
        context.getConfigurationProvider().core().setIdMappingEnabled(true);

        // Identity instructions must be blocked
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("setNativeUserId", "user-1"));
        JSONObject idAndKey = new JSONObject();
        idAndKey.put("userId", "user-2");
        idAndKey.put("userKey", "phone");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", idAndKey.toString()));

        // LOGIN_USER_ATTRIBUTES must also be blocked
        JSONObject userAttrEvent = new JSONObject();
        userAttrEvent.put("eventType", TrackEventType.LOGIN_USER_ATTRIBUTES);
        userAttrEvent.put("timestamp", 1700000001000L);
        JSONObject attrs = new JSONObject();
        attrs.put("vip", "gold");
        userAttrEvent.put("attributes", attrs);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("dispatchEvent", userAttrEvent.toString()));

        // Normal PAGE event must still be allowed
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageEventJson("/pages/public").toString()));
        drainTrackMainThread();

        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserKey()).isEmpty();
        Truth.assertThat(capturedEvents).hasSize(1);
        Truth.assertThat(capturedEvents.get(0)).isInstanceOf(HybridPageEvent.class);
        Truth.assertThat(capturedEvents.get(0).getDomain()).isEqualTo(APP_ID_READONLY);

        // Pre-populate native userId, then confirm clearNativeUserId is ALSO blocked when allowIdentityWrite == false
        TrackMainThread.trackMain().postActionToTrackMain(() -> context.getUserInfoProvider().setLoginUserId("host-user", "email"));
        drainTrackMainThread();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("host-user");

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("clearNativeUserId", ""));
        drainTrackMainThread();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("host-user");
        Truth.assertThat(context.getUserInfoProvider().getLoginUserKey()).isEqualTo("email");
    }

    @Test
    public void identityOperationsRespectIdMappingAndEmptyUserKey() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));
        UserInfoProvider userInfoProvider = context.getUserInfoProvider();

        // 1. setNativeUserId
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "user-basic"));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("user-basic");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEmpty();

        // 2. setNativeUserIdAndUserKey with idMappingEnabled == false ignores userKey
        JSONObject idWithKey = new JSONObject();
        idWithKey.put("userId", "user-nomap");
        idWithKey.put("userKey", "phone");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", idWithKey.toString()));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("user-nomap");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEmpty();

        // 3. setNativeUserIdAndUserKey with idMappingEnabled == true sets both userId and userKey
        context.getConfigurationProvider().core().setIdMappingEnabled(true);
        JSONObject mapped = new JSONObject();
        mapped.put("userId", "user-mapped");
        mapped.put("userKey", "phone");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", mapped.toString()));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("user-mapped");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEqualTo("phone");

        // 4. Empty string userKey clears userKey even when userId is unchanged
        JSONObject clearedKey = new JSONObject();
        clearedKey.put("userId", "user-mapped");
        clearedKey.put("userKey", "");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", clearedKey.toString()));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEqualTo("user-mapped");
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEmpty();

        // 5. clearNativeUserId clears both userId and userKey
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", mapped.toString()));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEqualTo("phone");

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("clearNativeUserId", ""));
        drainTrackMainThread();
        Truth.assertThat(userInfoProvider.getLoginUserId()).isEmpty();
        Truth.assertThat(userInfoProvider.getLoginUserKey()).isEmpty();
    }

    @Test
    public void overwritesForgedDomainAndStripsPageShowTimestamp() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        JSONObject forgedClick = new JSONObject();
        forgedClick.put("eventType", AutotrackEventType.VIEW_CLICK);
        forgedClick.put("timestamp", 1700000010000L);
        forgedClick.put("domain", "evil.forged.domain");
        forgedClick.put("pageShowTimestamp", 1699999999999L);
        forgedClick.put("path", "/pages/detail");
        forgedClick.put("xpath", "/page/button[0]");
        forgedClick.put("textValue", "Buy");
        forgedClick.put("index", 2);

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", forgedClick.toString()));
        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(1);
        HybridViewElementEvent event = (HybridViewElementEvent) capturedEvents.get(0);
        Truth.assertThat(event.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(event.getPageShowTimestamp()).isEqualTo(0L);
    }

    @Test
    public void parsesAllFiveEventTypesAndSerializesToJsonAndProtobuf() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        // 1. PAGE
        JSONObject page = new JSONObject();
        page.put("eventType", AutotrackEventType.PAGE);
        page.put("timestamp", 1700000001000L);
        page.put("path", "/pages/home/index");
        page.put("query", "from=banner");
        page.put("title", "Home Page");
        page.put("referralPage", "/pages/splash");
        page.put("protocolType", "https");

        // 2. CUSTOM (with path/query/attributes)
        JSONObject customWithPage = new JSONObject();
        customWithPage.put("eventType", TrackEventType.CUSTOM);
        customWithPage.put("timestamp", 1700000002000L);
        customWithPage.put("eventName", "add_to_cart");
        customWithPage.put("path", "/pages/item");
        customWithPage.put("query", "sku=42");
        JSONObject customAttrs = new JSONObject();
        customAttrs.put("price", "99");
        customAttrs.put("currency", "CNY");
        customWithPage.put("attributes", customAttrs);

        // 3. CUSTOM without path/query (onLaunch stage)
        JSONObject customOnLaunch = new JSONObject();
        customOnLaunch.put("eventType", TrackEventType.CUSTOM);
        customOnLaunch.put("timestamp", 1700000003000L);
        customOnLaunch.put("eventName", "mp_launch");
        JSONObject launchAttrs = new JSONObject();
        launchAttrs.put("scene", "1001");
        customOnLaunch.put("attributes", launchAttrs);

        // 4. VIEW_CLICK
        JSONObject viewClick = new JSONObject();
        viewClick.put("eventType", AutotrackEventType.VIEW_CLICK);
        viewClick.put("timestamp", 1700000004000L);
        viewClick.put("path", "/pages/home/index");
        viewClick.put("query", "tab=hot");
        viewClick.put("xpath", "/view/list/button");
        viewClick.put("textValue", "Checkout");
        viewClick.put("index", 3);
        viewClick.put("hyperlink", "https://example.com/checkout");

        // 5. VIEW_CHANGE
        JSONObject viewChange = new JSONObject();
        viewChange.put("eventType", AutotrackEventType.VIEW_CHANGE);
        viewChange.put("timestamp", 1700000005000L);
        viewChange.put("path", "/pages/search");
        viewChange.put("query", "source=top");
        viewChange.put("xpath", "/view/input");
        viewChange.put("textValue", "shoes");

        // 6. LOGIN_USER_ATTRIBUTES
        JSONObject userAttrs = new JSONObject();
        userAttrs.put("eventType", TrackEventType.LOGIN_USER_ATTRIBUTES);
        userAttrs.put("timestamp", 1700000006000L);
        JSONObject profile = new JSONObject();
        profile.put("tier", "platinum");
        userAttrs.put("attributes", profile);

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", page.toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", customWithPage.toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", customOnLaunch.toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", viewClick.toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", viewChange.toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", userAttrs.toString()));
        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(6);

        // Verify PAGE
        HybridPageEvent builtPage = (HybridPageEvent) capturedEvents.get(0);
        Truth.assertThat(builtPage.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtPage.getPath()).isEqualTo("/pages/home/index");
        Truth.assertThat(builtPage.getQuery()).isEqualTo("from=banner");
        Truth.assertThat(builtPage.getTitle()).isEqualTo("Home Page");
        Truth.assertThat(builtPage.getReferralPage()).isEqualTo("/pages/splash");
        Truth.assertThat(builtPage.getProtocolType()).isEqualTo("https");
        Truth.assertThat(builtPage.getTimestamp()).isEqualTo(1700000001000L);

        // Verify CUSTOM (with page)
        HybridCustomEvent builtCustom = (HybridCustomEvent) capturedEvents.get(1);
        Truth.assertThat(builtCustom.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtCustom.getEventName()).isEqualTo("add_to_cart");
        Truth.assertThat(builtCustom.getPath()).isEqualTo("/pages/item");
        Truth.assertThat(builtCustom.getQuery()).isEqualTo("sku=42");
        Truth.assertThat(builtCustom.getAttributes()).containsEntry("price", "99");
        Truth.assertThat(builtCustom.getAttributes()).containsEntry("currency", "CNY");

        // Verify CUSTOM (onLaunch, no path/query)
        HybridCustomEvent builtLaunch = (HybridCustomEvent) capturedEvents.get(2);
        Truth.assertThat(builtLaunch.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtLaunch.getEventName()).isEqualTo("mp_launch");
        Truth.assertThat(builtLaunch.getPath()).isEmpty();
        Truth.assertThat(builtLaunch.getQuery()).isEmpty();
        Truth.assertThat(builtLaunch.getAttributes()).containsEntry("scene", "1001");

        // Verify VIEW_CLICK
        HybridViewElementEvent builtClick = (HybridViewElementEvent) capturedEvents.get(3);
        Truth.assertThat(builtClick.getEventType()).isEqualTo(AutotrackEventType.VIEW_CLICK);
        Truth.assertThat(builtClick.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtClick.getPath()).isEqualTo("/pages/home/index");
        Truth.assertThat(builtClick.getQuery()).isEqualTo("tab=hot");
        Truth.assertThat(builtClick.getXpath()).isEqualTo("/view/list/button");
        Truth.assertThat(builtClick.getTextValue()).isEqualTo("Checkout");
        Truth.assertThat(builtClick.getIndex()).isEqualTo(3);
        Truth.assertThat(builtClick.getHyperlink()).isEqualTo("https://example.com/checkout");

        // Verify VIEW_CHANGE
        HybridViewElementEvent builtChange = (HybridViewElementEvent) capturedEvents.get(4);
        Truth.assertThat(builtChange.getEventType()).isEqualTo(AutotrackEventType.VIEW_CHANGE);
        Truth.assertThat(builtChange.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtChange.getPath()).isEqualTo("/pages/search");
        Truth.assertThat(builtChange.getQuery()).isEqualTo("source=top");
        Truth.assertThat(builtChange.getXpath()).isEqualTo("/view/input");
        Truth.assertThat(builtChange.getTextValue()).isEqualTo("shoes");
        Truth.assertThat(builtChange.getIndex()).isEqualTo(-1);

        // Verify LOGIN_USER_ATTRIBUTES
        LoginUserAttributesEvent builtUserAttrs = (LoginUserAttributesEvent) capturedEvents.get(5);
        Truth.assertThat(builtUserAttrs.getDomain()).isEqualTo(APP_ID_ALLOWED);
        Truth.assertThat(builtUserAttrs.getAttributes()).containsEntry("tier", "platinum");

        // Verify JSON & Protobuf serialization for every single built event
        for (BaseEvent event : capturedEvents) {
            EventByteArray jsonBytes = new JsonDataFetcher(EventFormatData.format(event)).executeData();
            Truth.assertThat(jsonBytes.getBodyData()).isNotNull();
            Truth.assertThat(jsonBytes.getMediaType()).isEqualTo("application/json");
            JSONObject serializedJson = new JSONObject(new String(jsonBytes.getBodyData(), StandardCharsets.UTF_8));
            Truth.assertThat(serializedJson.getString("eventType")).isEqualTo(event.getEventType());
            Truth.assertThat(serializedJson.getString("domain")).isEqualTo(APP_ID_ALLOWED);
            Truth.assertThat(serializedJson.has("pageShowTimestamp")).isFalse();

            EventByteArray protoBytes = new ProtobufDataFetcher(EventFormatData.format(event)).executeData();
            Truth.assertThat(protoBytes.getBodyData()).isNotNull();
            Truth.assertThat(protoBytes.getMediaType()).isEqualTo("application/protobuf");
            EventV3Protocol.EventV3Dto dto = EventV3Protocol.EventV3Dto.parseFrom(protoBytes.getBodyData());
            Truth.assertThat(dto.getDomain()).isEqualTo(APP_ID_ALLOWED);
            Truth.assertThat(dto.getEventType().name()).isEqualTo(event.getEventType());
            Truth.assertThat(dto.getPageShowTimestamp()).isEqualTo(0L);
        }
    }

    @Test
    public void supportsStringJsonObjectAndMapEnvelopeData() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        // 1. JSONObject envelope
        JSONObject jsonEnvelope = new JSONObject();
        jsonEnvelope.put("messageType", "dispatchEvent");
        jsonEnvelope.put("data", pageEventJson("/pages/from-jsonobject").toString());
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, jsonEnvelope);

        // 2. Map envelope with JSON String data
        Map<String, Object> mapEnvelope = new HashMap<>();
        mapEnvelope.put("messageType", "dispatchEvent");
        mapEnvelope.put("data", pageEventJson("/pages/from-map").toString());
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, mapEnvelope);

        // 3. Map envelope with nested Map event data
        Map<String, Object> nestedAttrs = new HashMap<>();
        nestedAttrs.put("k", "v");
        Map<String, Object> nestedEvent = new HashMap<>();
        nestedEvent.put("eventType", TrackEventType.CUSTOM);
        nestedEvent.put("timestamp", 1700000020000L);
        nestedEvent.put("eventName", "map_custom");
        nestedEvent.put("attributes", nestedAttrs);
        Map<String, Object> nestedEnvelope = new HashMap<>();
        nestedEnvelope.put("messageType", "dispatchEvent");
        nestedEnvelope.put("data", nestedEvent);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, nestedEnvelope);

        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(3);
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(0)).getPath()).isEqualTo("/pages/from-jsonobject");
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(1)).getPath()).isEqualTo("/pages/from-map");
        HybridCustomEvent mapCustom = (HybridCustomEvent) capturedEvents.get(2);
        Truth.assertThat(mapCustom.getEventName()).isEqualTo("map_custom");
        Truth.assertThat(mapCustom.getAttributes()).containsEntry("k", "v");
    }

    @Test
    public void handlesMalformedPayloadsAndExceptionsWithoutCrashing() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        // Null / primitive / broken JSON envelopes
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, null);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, "");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, "{not-valid-json");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, 12345);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, "{\"messageType\":\"unknownType\",\"data\":\"{}\"}");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, "{\"messageType\":\"dispatchEvent\",\"data\":\"{broken\"}");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, "{\"messageType\":\"dispatchEvent\",\"data\":123}");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"VISITOR_ATTRIBUTES\",\"attributes\":{\"a\":\"b\"}}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"PAGE\"}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"CUSTOM\"}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"VIEW_CLICK\",\"path\":\"/p\"}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"VIEW_CHANGE\",\"xpath\":\"/x\"}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", "{\"eventType\":\"LOGIN_USER_ATTRIBUTES\"}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", ""));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", "{broken"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", "{\"userId\":123}"));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", "{\"userId\":\"\"}"));

        // Cyclic map must not cause StackOverflowError
        Map<String, Object> cyclic = new HashMap<>();
        cyclic.put("messageType", "dispatchEvent");
        cyclic.put("data", cyclic);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, cyclic);

        drainTrackMainThread();

        Truth.assertThat(capturedEvents).isEmpty();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEmpty();
    }

    @Test
    public void defaultsProtocolTypeToUnimpWhenOmittedOrEmptyAndIgnoresEmptyUserId() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        // 1. Omitted protocolType -> defaults to "unimp"
        JSONObject pageNoProtocol = new JSONObject();
        pageNoProtocol.put("eventType", AutotrackEventType.PAGE);
        pageNoProtocol.put("timestamp", 1700000000111L);
        pageNoProtocol.put("path", "/pages/no-protocol");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageNoProtocol.toString()));

        // 2. Empty string protocolType -> defaults to "unimp"
        JSONObject pageEmptyProtocol = new JSONObject();
        pageEmptyProtocol.put("eventType", AutotrackEventType.PAGE);
        pageEmptyProtocol.put("timestamp", 1700000000222L);
        pageEmptyProtocol.put("path", "/pages/empty-protocol");
        pageEmptyProtocol.put("protocolType", "");
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageEmptyProtocol.toString()));

        // 3. Non-string protocolType -> defaults to "unimp"
        JSONObject pageNonStringProtocol = new JSONObject();
        pageNonStringProtocol.put("eventType", AutotrackEventType.PAGE);
        pageNonStringProtocol.put("timestamp", 1700000000333L);
        pageNonStringProtocol.put("path", "/pages/non-string-protocol");
        pageNonStringProtocol.put("protocolType", 123);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageNonStringProtocol.toString()));

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "keep-user"));
        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(3);
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(0)).getProtocolType()).isEqualTo("unimp");
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(1)).getProtocolType()).isEqualTo("unimp");
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(2)).getProtocolType()).isEqualTo("unimp");
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("keep-user");

        // Empty userId in setNativeUserId must not clear existing userId
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", ""));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserIdAndUserKey", "{\"userId\":\"\",\"userKey\":\"k\"}"));
        drainTrackMainThread();
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEqualTo("keep-user");
    }

    @Test
    public void convertsArraysInMapPayloadToJsonArrays() {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("tags", new String[]{"a", "b"});
        attrs.put("scores", new int[]{1, 2, 3});
        attrs.put("nested", new Object[]{new String[]{"x"}, 42});

        Map<String, Object> eventMap = new HashMap<>();
        eventMap.put("eventType", TrackEventType.CUSTOM);
        eventMap.put("timestamp", 1700000030000L);
        eventMap.put("eventName", "array_custom");
        eventMap.put("attributes", attrs);

        Map<String, Object> envelope = new HashMap<>();
        envelope.put("messageType", "dispatchEvent");
        envelope.put("data", eventMap);

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelope);

        // Cyclic Object[] must not cause StackOverflowError
        Object[] cyclicArray = new Object[1];
        cyclicArray[0] = cyclicArray;
        Map<String, Object> cyclicAttrs = new HashMap<>();
        cyclicAttrs.put("loop", cyclicArray);
        Map<String, Object> cyclicEvent = new HashMap<>();
        cyclicEvent.put("eventType", TrackEventType.CUSTOM);
        cyclicEvent.put("eventName", "cyclic_array_custom");
        cyclicEvent.put("attributes", cyclicAttrs);
        Map<String, Object> cyclicEnvelope = new HashMap<>();
        cyclicEnvelope.put("messageType", "dispatchEvent");
        cyclicEnvelope.put("data", cyclicEvent);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, cyclicEnvelope);

        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(1);
        HybridCustomEvent customEvent = (HybridCustomEvent) capturedEvents.get(0);
        Truth.assertThat(customEvent.getAttributes().get("tags")).isEqualTo("[\"a\",\"b\"]");
        Truth.assertThat(customEvent.getAttributes().get("scores")).isEqualTo("[1,2,3]");
        Truth.assertThat(customEvent.getAttributes().get("nested")).isEqualTo("[[\"x\"],42]");
    }

    @Test
    public void handlesUnregisteredModuleGracefully() throws Exception {
        // Shut down tracker with registered module and start a fresh one without UniAppLibraryGioModule
        tracker.shutdown();
        Truth.assertThat(UniAppPluginProvider.get().getTrackerContext()).isNull();

        CoreConfiguration coreConfig = new CoreConfiguration("UniAppTest", "growingio://uniapp")
                .setDataSourceId("test-datasource")
                .setDataCollectionEnabled(true)
                .setIdMappingEnabled(false);
        TrackerLifecycleProviderFactory.create().createConfigurationProviderWithConfig(coreConfig, new HashMap<>());
        tracker = new Tracker(application);
        context = tracker.getContext();
        drainTrackMainThread();
        capturedEvents.clear();
        context.getEventBuilderProvider().addEventBuildInterceptor(new EventBuildInterceptor() {
            @Override
            public void eventWillBuild(BaseEvent.BaseBuilder<?> eventBuilder) {
            }

            @Override
            public void eventDidBuild(GEvent event) {
                if (event instanceof BaseEvent) {
                    capturedEvents.add((BaseEvent) event);
                }
            }
        });

        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));
        Truth.assertThat(UniAppPluginProvider.get().getTrackerContext()).isNull();

        // Events still dispatch; identity operations are safely skipped
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageEventJson("/pages/unregistered").toString()));
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("setNativeUserId", "skipped-user"));
        drainTrackMainThread();

        Truth.assertThat(capturedEvents).hasSize(1);
        Truth.assertThat(((HybridPageEvent) capturedEvents.get(0)).getPath()).isEqualTo("/pages/unregistered");
        Truth.assertThat(context.getUserInfoProvider().getLoginUserId()).isEmpty();

        // Data collection disabled still blocks events via TrackMainThread
        capturedEvents.clear();
        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", pageEventJson("/pages/disabled").toString()));
        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
    }

    @Test
    public void dropsOversizedStringPayload() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_ALLOWED, true));

        StringBuilder bigValue = new StringBuilder(GrowingUniAppPlugin.MAX_PAYLOAD_LENGTH + 32);
        for (int i = 0; i < GrowingUniAppPlugin.MAX_PAYLOAD_LENGTH + 32; i++) {
            bigValue.append('a');
        }
        JSONObject bigAttrs = new JSONObject();
        bigAttrs.put("blob", bigValue.toString());
        JSONObject bigEvent = new JSONObject();
        bigEvent.put("eventType", TrackEventType.CUSTOM);
        bigEvent.put("eventName", "oversized_event");
        bigEvent.put("attributes", bigAttrs);

        // Oversized envelope string
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, envelopeJson("dispatchEvent", bigEvent.toString()));
        // Normal envelope (Map) with oversized event JSON string
        Map<String, Object> mapEnvelope = new HashMap<>();
        mapEnvelope.put("messageType", "dispatchEvent");
        mapEnvelope.put("data", bigEvent.toString());
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, mapEnvelope);
        // Normal envelope (Map) with oversized JSONObject event
        Map<String, Object> jsonObjEnvelope = new HashMap<>();
        jsonObjEnvelope.put("messageType", "dispatchEvent");
        jsonObjEnvelope.put("data", bigEvent);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, jsonObjEnvelope);
        // Normal envelope (Map) with oversized nested Map event
        Map<String, Object> bigMapAttrs = new HashMap<>();
        bigMapAttrs.put("blob", bigValue.toString());
        Map<String, Object> bigMapEvent = new HashMap<>();
        bigMapEvent.put("eventType", TrackEventType.CUSTOM);
        bigMapEvent.put("eventName", "oversized_map_event");
        bigMapEvent.put("attributes", bigMapAttrs);
        Map<String, Object> nestedMapEnvelope = new HashMap<>();
        nestedMapEnvelope.put("messageType", "dispatchEvent");
        nestedMapEnvelope.put("data", bigMapEvent);
        GrowingUniAppPlugin.onUniMPEvent(APP_ID_ALLOWED, BRIDGE_EVENT, nestedMapEnvelope);

        drainTrackMainThread();
        Truth.assertThat(capturedEvents).isEmpty();
    }

    @Test
    public void stripsDisallowedSystemFieldsBeforeParsing() throws Exception {
        GrowingUniAppPlugin.configure(Collections.singletonMap(APP_ID_READONLY, false));
        TrackMainThread.trackMain().postActionToTrackMain(() -> context.getUserInfoProvider().setLoginUserId("native-user", null));
        drainTrackMainThread();

        List<String> willBuildUserIds = new CopyOnWriteArrayList<>();
        List<String> willBuildTimezones = new CopyOnWriteArrayList<>();
        context.getEventBuilderProvider().addEventBuildInterceptor(new EventBuildInterceptor() {
            @Override
            public void eventWillBuild(BaseEvent.BaseBuilder<?> eventBuilder) {
                BaseEvent snapshot = eventBuilder.build();
                willBuildUserIds.add(snapshot.getUserId());
                willBuildTimezones.add(snapshot.getTimezoneOffset());
            }

            @Override
            public void eventDidBuild(GEvent event) {
            }
        });

        JSONObject forged = new JSONObject();
        forged.put("eventType", TrackEventType.CUSTOM);
        forged.put("timestamp", 1700000040000L);
        forged.put("eventName", "forged_system_fields");
        forged.put("userId", "evil-user");
        forged.put("userKey", "evil-key");
        forged.put("sessionId", "evil-session");
        forged.put("deviceId", "evil-device");
        forged.put("eventSequenceId", 999999L);
        forged.put("platform", "EvilOS");
        forged.put("timezoneOffset", "-999");

        GrowingUniAppPlugin.onUniMPEvent(APP_ID_READONLY, BRIDGE_EVENT, envelopeJson("dispatchEvent", forged.toString()));
        drainTrackMainThread();

        Truth.assertThat(willBuildUserIds).containsExactly("");
        Truth.assertThat(willBuildTimezones).containsExactly("");
        Truth.assertThat(capturedEvents).hasSize(1);
        HybridCustomEvent built = (HybridCustomEvent) capturedEvents.get(0);
        Truth.assertThat(built.getUserId()).isEqualTo("native-user");
        Truth.assertThat(built.getSessionId()).isNotEqualTo("evil-session");
        Truth.assertThat(built.getDeviceId()).isNotEqualTo("evil-device");
        Truth.assertThat(built.getEventSequenceId()).isNotEqualTo(999999L);
        Truth.assertThat(built.getPlatform()).isEqualTo("Android");
        Truth.assertThat(built.getTimezoneOffset()).isNotEqualTo("-999");
    }

    private static String envelopeJson(String messageType, String data) throws JSONException {
        JSONObject envelope = new JSONObject();
        envelope.put("messageType", messageType);
        envelope.put("data", data);
        return envelope.toString();
    }

    private static JSONObject pageEventJson(String path) throws JSONException {
        JSONObject event = new JSONObject();
        event.put("eventType", AutotrackEventType.PAGE);
        event.put("timestamp", 1700000000000L);
        event.put("path", path);
        return event;
    }

    private static void drainTrackMainThread() {
        CountDownLatch latch = new CountDownLatch(1);
        TrackMainThread.trackMain().postActionToTrackMain(latch::countDown);
        try {
            Truth.assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for TrackMainThread", e);
        }
    }
}
