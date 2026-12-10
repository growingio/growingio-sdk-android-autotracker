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
package com.growingio.android.sdk.track.providers;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Handler;

import androidx.test.core.app.ApplicationProvider;

import com.google.common.truth.Truth;
import com.growingio.android.database.DatabaseDataLoader;
import com.growingio.android.database.EventDataContentProvider;
import com.growingio.android.database.EventDataSQLiteOpenHelper;
import com.growingio.android.database.EventDataTable;
import com.growingio.android.json.JsonDataLoader;
import com.growingio.android.protobuf.EventV3Protocol;
import com.growingio.android.protobuf.ProtobufDataLoader;
import com.growingio.android.sdk.CoreConfiguration;
import com.growingio.android.sdk.Tracker;
import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.TrackMainThread;
import com.growingio.android.sdk.track.events.CustomEvent;
import com.growingio.android.sdk.track.middleware.EventDatabase;
import com.growingio.android.sdk.track.middleware.EventDbResult;
import com.growingio.android.sdk.track.middleware.SendResponse;
import com.growingio.android.sdk.track.middleware.format.EventByteArray;
import com.growingio.android.sdk.track.middleware.format.EventFormatData;
import com.growingio.android.sdk.track.modelloader.DataFetcher;
import com.growingio.android.sdk.track.modelloader.ModelLoader;
import com.growingio.android.sdk.track.modelloader.ModelLoaderFactory;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ContentProviderController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner.class)
public class ForceLoginEventSenderTest {

    private final ContentProviderController<TestEventDataContentProvider> controller =
            Robolectric.buildContentProvider(TestEventDataContentProvider.class);
    private final Application application = ApplicationProvider.getApplicationContext();

    private Tracker tracker;
    private TrackerContext context;
    private EventSenderProvider eventSenderProvider;
    private TestEventDataContentProvider contentProvider;

    @Before
    public void setup() {
        application.getSharedPreferences("growing3_force_login", Context.MODE_PRIVATE).edit().clear().commit();
        ProviderInfo providerInfo = new ProviderInfo();
        providerInfo.authority = application.getPackageName() + "." + EventDataContentProvider.CONTENT_PROVIDER_NAME;
        contentProvider = controller.create(providerInfo).get();
        startTracker(true);
        eventSenderProvider.removeAllEvents();
    }

    private void startTracker(boolean forceLogin) {
        CoreConfiguration configuration = new CoreConfiguration("ForceLoginEventSenderTest", "growingio://force-login");
        configuration.setForceLogin(forceLogin);
        configuration.setDataUploadInterval(0);
        configuration.setDataCollectionEnabled(false);
        TrackerLifecycleProviderFactory.create().createConfigurationProviderWithConfig(configuration, new HashMap<>());
        tracker = new Tracker(application);
        configuration.setDataCollectionEnabled(true);
        context = tracker.getContext();

        context.getRegistry().register(EventDatabase.class, EventDbResult.class, new DatabaseDataLoader.Factory(context));
        eventSenderProvider = context.getProvider(EventSenderProvider.class);
    }

    private void restartTracker() {
        restartTracker(true);
    }

    private void restartTracker(boolean forceLogin) {
        tracker.shutdown();
        contentProvider.dbHelper.close();
        startTracker(forceLogin);
    }

    @After
    public void tearDown() {
        eventSenderProvider.removeAllEvents();
        tracker.shutdown();
        contentProvider.shutdown();
        application.getSharedPreferences("growing3_force_login", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void identifyPersistsPendingJsonEventsWhileOffline() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        // 老版本或此前启动已确认身份的事件：不带待替换标志
        CustomEvent legacy = legacyEvent("legacy-json");
        // 本次启动 identify 前的事件：自动生成的设备 ID + 待替换标志
        CustomEvent pending = customEvent("pending-json");
        Truth.assertThat(legacy.isForceLoginPending()).isFalse();
        Truth.assertThat(pending.isForceLoginPending()).isTrue();
        Truth.assertThat(pending.getDeviceId()).isEqualTo(generatedDeviceId);
        eventSenderProvider.cacheEvent(legacy);
        eventSenderProvider.cacheEvent(pending);
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });

        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).isEmpty();
        Truth.assertThat(storedJsonDeviceIds())
                .containsExactly("legacy-json", generatedDeviceId, "pending-json", generatedDeviceId);
        Truth.assertThat(jsonDeviceIds(queryEvents(pending).getData()))
                .containsExactly("legacy-json", generatedDeviceId);
        Truth.assertThat(pendingFlags()).containsExactly(0, 1).inOrder();

        ConnectivityManager manager = (ConnectivityManager) application.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo network = manager.getActiveNetworkInfo();
        ShadowConnectivityManager connectivity = Shadows.shadowOf(manager);
        connectivity.setActiveNetworkInfo(null);
        tracker.identify("  visitor-json  ");
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();
        Truth.assertThat(requests).isEmpty();
        Truth.assertThat(pendingFlags()).containsExactly(0, 0).inOrder();
        Truth.assertThat(jsonDeviceIds(queryEvents(pending).getData()))
                .containsExactly("legacy-json", generatedDeviceId, "pending-json", "  visitor-json  ");

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent newPending = customEvent("next-launch-json");
        eventSenderProvider.cacheEvent(newPending);
        Truth.assertThat(pendingFlags()).containsExactly(0, 0, 1).inOrder();
        connectivity.setActiveNetworkInfo(network);
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        tracker.identify("visitor-B");
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(requests.get(0)))
                .containsExactly("legacy-json", generatedDeviceId, "pending-json", "  visitor-json  ",
                        "next-launch-json", "visitor-B");
        Truth.assertThat(queryEvents(pending).getSum()).isEqualTo(0);
    }

    @Test
    public void protobufRetryKeepsConfirmedDeviceIdAcrossRestart() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new ProtobufDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        CustomEvent legacy = legacyEvent("legacy-protobuf");
        CustomEvent pending = customEvent("pending-protobuf");
        eventSenderProvider.cacheEvent(legacy);
        eventSenderProvider.cacheEvent(pending);
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(requests.size() == 1 ? 503 : 204, 1000L);
        });

        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).isEmpty();
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-protobuf")).isTrue();
        eventSenderProvider.sendEvents(false);

        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(protobufDeviceIds(requests.get(0)))
                .containsExactly("legacy-protobuf", generatedDeviceId, "pending-protobuf", "visitor-protobuf");
        EventDbResult cachedAfterFailure = queryEvents(pending);
        Truth.assertThat(cachedAfterFailure.getSum()).isEqualTo(2);
        Truth.assertThat(protobufDeviceIds(cachedAfterFailure.getData()))
                .containsExactly("legacy-protobuf", generatedDeviceId, "pending-protobuf", "visitor-protobuf");
        Truth.assertThat(pendingFlags()).containsExactly(0, 0).inOrder();

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new ProtobufDataLoader.Factory());
        eventSenderProvider.cacheEvent(customEvent("next-launch-protobuf"));
        Truth.assertThat(pendingFlags()).containsExactly(0, 0, 1).inOrder();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        ForceLoginProvider restarted = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(restarted.identify("visitor-B")).isTrue();
        eventSenderProvider.sendEvents(false);
        Map<String, String> retried = new HashMap<>();
        for (byte[] request : requests.subList(1, requests.size())) {
            retried.putAll(protobufDeviceIds(request));
        }
        Truth.assertThat(retried).containsExactly("legacy-protobuf", generatedDeviceId, "pending-protobuf", "visitor-protobuf",
                "next-launch-protobuf", "visitor-B");
        Truth.assertThat(queryEvents(pending).getSum()).isEqualTo(0);
    }

    @Test
    public void disabledForceLoginConfirmsJsonBeforeUpload() throws Exception {
        assertDisabledForceLoginConfirmsBeforeUpload(new JsonDataLoader.Factory(), this::jsonDeviceIds);
    }

    @Test
    public void disabledForceLoginConfirmsProtobufBeforeUpload() throws Exception {
        assertDisabledForceLoginConfirmsBeforeUpload(new ProtobufDataLoader.Factory(), this::protobufDeviceIds);
    }

    private void assertDisabledForceLoginConfirmsBeforeUpload(ModelLoaderFactory<EventFormatData, EventByteArray> formatter,
                                                              DeviceIdsDecoder decoder) throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, formatter);
        String generated = tracker.getDeviceId();
        eventSenderProvider.cacheEvent(legacyEvent("legacy"));
        ForceLoginProvider originalIdentity = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(originalIdentity.identify("visitor-A")).isTrue();

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, formatter);
        CustomEvent pending = customEvent("pending");
        eventSenderProvider.cacheEvent(pending);
        Truth.assertThat(pendingFlags()).containsExactly(0, 1).inOrder();

        // 关闭 forceLogin 后即使离线也应立即确认遗留待确认事件，避免后续重启再开 forceLogin 时串号
        ConnectivityManager manager = (ConnectivityManager) application.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo network = manager.getActiveNetworkInfo();
        ShadowConnectivityManager connectivity = Shadows.shadowOf(manager);
        connectivity.setActiveNetworkInfo(null);
        try {
            restartTracker(false);
            context.getRegistry().register(EventFormatData.class, EventByteArray.class, formatter);
            eventSenderProvider.sendEvents(false);
            Truth.assertThat(pendingFlags()).containsExactly(0, 0).inOrder();
            Truth.assertThat(decoder.decode(queryEvents(pending).getData()))
                    .containsExactly("legacy", generated, "pending", "visitor-A");
        } finally {
            connectivity.setActiveNetworkInfo(network);
        }
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(503, 1000L);
        });
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(decoder.decode(requests.get(0))).containsExactly("legacy", generated, "pending", "visitor-A");

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, formatter);
        ForceLoginProvider restartedIdentity = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(restartedIdentity.identify("visitor-B")).isTrue();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(2);
        Truth.assertThat(decoder.decode(requests.get(1))).containsExactly("legacy", generated, "pending", "visitor-A");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void sendEventsWhileCollectionDisabledDoesNotGenerateDeviceId() {
        tracker.shutdown();
        contentProvider.dbHelper.close();
        application.getSharedPreferences("growing_profile", Context.MODE_PRIVATE).edit().clear().commit();

        CoreConfiguration configuration = new CoreConfiguration("ForceLoginEventSenderTest", "growingio://force-login");
        configuration.setForceLogin(false);
        configuration.setAndroidIdEnabled(true);
        configuration.setDataUploadInterval(0);
        configuration.setDataCollectionEnabled(false);
        TrackerLifecycleProviderFactory.create().createConfigurationProviderWithConfig(configuration, new HashMap<>());
        tracker = new Tracker(application);
        context = tracker.getContext();
        context.getRegistry().register(EventDatabase.class, EventDbResult.class, new DatabaseDataLoader.Factory(context));
        eventSenderProvider = context.getProvider(EventSenderProvider.class);

        eventSenderProvider.sendEvents(false);

        PersistentDataProvider persistentDataProvider = context.getProvider(PersistentDataProvider.class);
        Truth.assertThat(persistentDataProvider.getDeviceId()).isEmpty();
    }

    @Test
    public void identifyIsVisibleWhileTrackMainIsBusy() throws Exception {
        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TrackMainThread.trackMain().postActionToTrackMain(() -> {
            busy.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            Truth.assertThat(busy.await(5, TimeUnit.SECONDS)).isTrue();
            tracker.identify("visitor-A");
            Truth.assertThat(tracker.getDeviceId()).isEqualTo("visitor-A");
            tracker.identify("visitor-B");
            Truth.assertThat(tracker.getDeviceId()).isEqualTo("visitor-A");
        } finally {
            release.countDown();
        }
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    public void identifyInDynamicPropertiesConfirmsEarlierAndCurrentEvents() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent earlierPending = customEvent("earlier-pending");
        eventSenderProvider.cacheEvent(earlierPending);
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        tracker.setDynamicGeneralPropsGenerator(() -> {
            tracker.identify("visitor-dynamic");
            return Collections.singletonMap("source", "dynamic");
        });
        FutureTask<CustomEvent> build = new FutureTask<>(() -> {
            CustomEvent event = (CustomEvent) context.getEventBuilderProvider()
                    .onGenerateGEvent(new CustomEvent.Builder().setEventName("from-callback"));
            eventSenderProvider.sendEvent(event);
            return event;
        });
        TrackMainThread.trackMain().postActionToTrackMain(build);
        CustomEvent event = build.get(5, TimeUnit.SECONDS);
        Truth.assertThat(event.getDeviceId()).isEqualTo("visitor-dynamic");
        Truth.assertThat(event.isForceLoginPending()).isFalse();
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();

        Map<String, String> uploaded = new HashMap<>();
        for (byte[] request : requests) {
            uploaded.putAll(jsonDeviceIds(request));
        }
        Truth.assertThat(uploaded).containsExactly("earlier-pending", "visitor-dynamic", "from-callback", "visitor-dynamic");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void identifyOrdersFlushBehindQueuedDataCollectionChanges() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent pending = customEvent("queued-before-opt-out");
        eventSenderProvider.cacheEvent(pending);
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });

        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TrackMainThread.trackMain().postActionToTrackMain(() -> {
            busy.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            Truth.assertThat(busy.await(5, TimeUnit.SECONDS)).isTrue();
            tracker.setDataCollectionEnabled(false);
            tracker.identify("visitor-opt-out");
            Truth.assertThat(tracker.getDeviceId()).isEqualTo("visitor-opt-out");
        } finally {
            release.countDown();
        }
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();
        Truth.assertThat(requests).isEmpty();
        Truth.assertThat(pendingFlags()).containsExactly(0);
        Truth.assertThat(jsonDeviceIds(queryEvents(pending).getData()))
                .containsExactly("queued-before-opt-out", "visitor-opt-out");

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        CountDownLatch busyOptIn = new CountDownLatch(1);
        CountDownLatch releaseOptIn = new CountDownLatch(1);
        TrackMainThread.trackMain().postActionToTrackMain(() -> {
            busyOptIn.countDown();
            try {
                releaseOptIn.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            Truth.assertThat(busyOptIn.await(5, TimeUnit.SECONDS)).isTrue();
            tracker.setDataCollectionEnabled(true);
            tracker.identify("visitor-opt-in");
        } finally {
            releaseOptIn.countDown();
        }
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();
        Map<String, String> uploadedAfterOptIn = new HashMap<>();
        for (byte[] request : requests) {
            uploadedAfterOptIn.putAll(jsonDeviceIds(request));
        }
        Truth.assertThat(uploadedAfterOptIn).containsEntry("queued-before-opt-out", "visitor-opt-out");
        Truth.assertThat(uploadedAfterOptIn).containsEntry("VISIT", "visitor-opt-in");
    }

    @Test
    public void identifyWaitsForAnInFlightPendingInsert() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent pending = customEvent("in-flight");
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        contentProvider.pausePendingInsert = true;
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            Future<?> insertion = writer.submit(() -> eventSenderProvider.cacheEvent(pending));
            Truth.assertThat(contentProvider.insertStarted.await(5, TimeUnit.SECONDS)).isTrue();
            tracker.identify("visitor-A");
            CountDownLatch identifyFinished = afterIdentifyWork();
            Truth.assertThat(identifyFinished.await(200, TimeUnit.MILLISECONDS)).isFalse();

            contentProvider.finishInsert.countDown();
            insertion.get(5, TimeUnit.SECONDS);
            Truth.assertThat(identifyFinished.await(5, TimeUnit.SECONDS)).isTrue();
            Truth.assertThat(requests).hasSize(1);
            Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("in-flight", "visitor-A");
            Truth.assertThat(pendingFlags()).isEmpty();
        } finally {
            contentProvider.finishInsert.countDown();
            writer.shutdownNow();
        }
    }

    @Test
    public void confirmsLateJsonEventsBeforeTheyCanBeSent() throws Exception {
        assertConfirmsLateEventsBeforeSending(new JsonDataLoader.Factory(), this::jsonDeviceIds);
    }

    @Test
    public void confirmsLateProtobufEventsBeforeTheyCanBeSent() throws Exception {
        assertConfirmsLateEventsBeforeSending(new ProtobufDataLoader.Factory(), this::protobufDeviceIds);
    }

    private void assertConfirmsLateEventsBeforeSending(ModelLoaderFactory<EventFormatData, EventByteArray> formatter,
                                                       DeviceIdsDecoder decoder) throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, formatter);
        CustomEvent lateLocalEvent = customEvent("late-local");
        CustomEvent lateSharedEvent = customEvent("late-shared");
        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        tracker.identify("visitor-A");
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();

        eventSenderProvider.cacheEvent(lateLocalEvent);
        Truth.assertThat(pendingFlags()).containsExactly(0);
        Truth.assertThat(decoder.decode(queryEvents(lateLocalEvent).getData())).containsExactly("late-local", "visitor-A");

        // Simulate a pending row inserted by another process sharing the provider.
        byte[] sharedData = context.getRegistry().executeData(EventFormatData.format(lateSharedEvent),
                EventFormatData.class, EventByteArray.class).getBodyData();
        insertPendingEvent(sharedData, lateSharedEvent.getSendPolicy());
        Truth.assertThat(pendingFlags()).containsExactly(0, 1).inOrder();
        List<byte[]> requests = new ArrayList<>();
        List<byte[]> storedAtSend = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            Truth.assertThat(pendingFlags()).containsExactly(0, 0).inOrder();
            storedAtSend.add(queryEvents(lateLocalEvent).getData());
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).isEmpty();
        context.getConfigurationProvider().core().setDataCollectionEnabled(true);
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(decoder.decode(storedAtSend.get(0)))
                .containsExactly("late-local", "visitor-A", "late-shared", "visitor-A");
        Truth.assertThat(decoder.decode(requests.get(0)))
                .containsExactly("late-local", "visitor-A", "late-shared", "visitor-A");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void rollsBackAllPagesAndRetriesConfirmationWithTheSameDeviceId() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        Map<String, String> expected = new HashMap<>();
        long failingRowId = 0;
        int eventCount = 105;
        for (int i = 1; i <= eventCount; i++) {
            String name = "pending-" + i;
            CustomEvent event = customEvent(name);
            long rowId = insertPendingEvent(EventBuilderProvider.toJson(event).toString().getBytes(StandardCharsets.UTF_8),
                    event.getSendPolicy());
            if (i == 101) {
                failingRowId = rowId;
            }
            expected.put(name, "visitor-A");
        }
        SQLiteDatabase db = contentProvider.dbHelper.getWritableDatabase();
        db.execSQL("CREATE TRIGGER fail_pending_update BEFORE UPDATE OF _data ON events "
                + "WHEN OLD._id = " + failingRowId + " AND (SELECT COUNT(*) FROM events WHERE _force_login_pending = 0) = 100 "
                + "BEGIN SELECT RAISE(ABORT, 'test failure on the second page'); END");

        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).isEmpty();
        try (Cursor rows = db.query(EventDataTable.TABLE_EVENTS,
                new String[]{EventDataTable.COLUMN_FORCE_LOGIN_PENDING, EventDataTable.COLUMN_DATA},
                null, null, null, null, EventDataTable.COLUMN_ID)) {
            Truth.assertThat(rows.getCount()).isEqualTo(eventCount);
            while (rows.moveToNext()) {
                Truth.assertThat(rows.getInt(0)).isEqualTo(1);
                JSONObject stored = new JSONObject(new String(rows.getBlob(1), StandardCharsets.UTF_8));
                Truth.assertThat(stored.getString("deviceId")).isEqualTo(generatedDeviceId);
            }
        }
        Truth.assertThat(forceLoginProvider.identify("visitor-B")).isFalse();

        db.execSQL("DROP TRIGGER fail_pending_update");
        eventSenderProvider.sendEvents(false);
        Map<String, String> sent = new HashMap<>();
        int sentCount = 0;
        for (byte[] request : requests) {
            sentCount += new JSONArray(new String(request, StandardCharsets.UTF_8)).length();
            sent.putAll(jsonDeviceIds(request));
        }
        Truth.assertThat(sentCount).isEqualTo(eventCount);
        Truth.assertThat(sent).containsExactlyEntriesIn(expected);
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void sendsEventThatGrowsPastTheOriginalSizeLimitBeforeTheNextEvent() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        int originalSizeLimit = 2 * 1000 * 1024;
        CustomEvent large = customEvent("large");
        JSONObject data = EventBuilderProvider.toJson(large).put("padding", "");
        int targetSize = originalSizeLimit - 64;
        char[] padding = new char[targetSize - data.toString().getBytes(StandardCharsets.UTF_8).length];
        Arrays.fill(padding, 'x');
        data.put("padding", new String(padding));
        byte[] original = data.toString().getBytes(StandardCharsets.UTF_8);
        Truth.assertThat(original.length).isEqualTo(targetSize);
        long largeRowId = insertPendingEvent(original, large.getSendPolicy());
        eventSenderProvider.cacheEvent(customEvent("next"));

        char[] id = new char[1000];
        Arrays.fill(id, '"');
        String visitorId = new String(id);
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            if (requests.isEmpty()) {
                try (Cursor row = contentProvider.dbHelper.getReadableDatabase().query(EventDataTable.TABLE_EVENTS,
                        new String[]{"length(" + EventDataTable.COLUMN_DATA + ")", EventDataTable.COLUMN_FORCE_LOGIN_PENDING},
                        EventDataTable.COLUMN_ID + "=?", new String[]{Long.toString(largeRowId)}, null, null, null)) {
                    Truth.assertThat(row.moveToFirst()).isTrue();
                    Truth.assertThat(row.getInt(0)).isGreaterThan(originalSizeLimit);
                    Truth.assertThat(row.getInt(1)).isEqualTo(0);
                }
            } else {
                Truth.assertThat(pendingFlags()).containsExactly(0);
            }
            requests.add(events);
            return new SendResponse(204, 1000L);
        });

        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify(visitorId)).isTrue();
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(2);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("large", visitorId);
        Truth.assertThat(jsonDeviceIds(requests.get(1))).containsExactly("next", visitorId);
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void confirmsAcrossDatabasePagesAndSkipsMalformedRecords() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent pending = customEvent("pending");
        byte[] data = EventBuilderProvider.toJson(pending).toString().getBytes();
        SQLiteDatabase db = contentProvider.dbHelper.getWritableDatabase();
        db.insertOrThrow(EventDataTable.TABLE_EVENTS, null,
                EventDataTable.putValues("{malformed}".getBytes(), "TRACK", pending.getSendPolicy(), true));
        for (int i = 0; i < 105; i++) {
            db.insertOrThrow(EventDataTable.TABLE_EVENTS, null, EventDataTable.putValues(data, "TRACK", pending.getSendPolicy(), true));
        }

        context.getConfigurationProvider().core().setDataCollectionEnabled(false);
        tracker.identify("visitor-A");
        Truth.assertThat(afterIdentifyWork().await(5, TimeUnit.SECONDS)).isTrue();

        try (Cursor cursor = db.query(EventDataTable.TABLE_EVENTS,
                new String[]{EventDataTable.COLUMN_FORCE_LOGIN_PENDING, EventDataTable.COLUMN_DATA},
                null, null, null, null, EventDataTable.COLUMN_ID)) {
            Truth.assertThat(cursor.getCount()).isEqualTo(105);
            while (cursor.moveToNext()) {
                Truth.assertThat(cursor.getInt(0)).isEqualTo(0);
                Truth.assertThat(new JSONObject(new String(cursor.getBlob(1))).getString("deviceId")).isEqualTo("visitor-A");
            }
        }

        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        context.getConfigurationProvider().core().setDataCollectionEnabled(true);
        eventSenderProvider.sendEvents(false);
        int sentCount = 0;
        for (byte[] request : requests) {
            sentCount += new JSONArray(new String(request, StandardCharsets.UTF_8)).length();
        }
        Truth.assertThat(sentCount).isEqualTo(105);
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void missingColumnFailsClosedAndSelfHealsOnRetry() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        CustomEvent legacy = legacyEvent("legacy-before-migration");
        byte[] legacyBytes = EventBuilderProvider.toJson(legacy).toString().getBytes(StandardCharsets.UTF_8);

        contentProvider.dbHelper.close();
        application.deleteDatabase("growingio.db");
        SQLiteDatabase oldDb = application.openOrCreateDatabase("growingio.db", Context.MODE_PRIVATE, null);
        oldDb.execSQL("CREATE TABLE IF NOT EXISTS " + EventDataTable.TABLE_EVENTS + "("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "_created INTEGER NOT NULL,"
                + "_modified INTEGER NOT NULL,"
                + "_data BLOB NOT NULL,"
                + "_event_type TEXT NOT NULL,"
                + "_policy INTEGER NOT NULL);");
        oldDb.setVersion(1);
        oldDb.insertOrThrow(EventDataTable.TABLE_EVENTS, null,
                EventDataTable.putValues(legacyBytes, "TRACK", legacy.getSendPolicy(), false));
        oldDb.close();

        final boolean[] failColumnMigration = {true};
        contentProvider.dbHelper = new EventDataSQLiteOpenHelper(application) {
            @Override
            protected void ensureForceLoginPendingColumn(SQLiteDatabase db) {
                if (failColumnMigration[0]) {
                    throw new SQLiteException("transient migration failure");
                }
                super.ensureForceLoginPendingColumn(db);
            }
        };

        // 缺列时 pending 事件入库显式失败，不剥离标志降级成普通事件
        CustomEvent failedWhileMissing = customEvent("failed-while-missing");
        eventSenderProvider.cacheEvent(failedWhileMissing);
        try (SQLiteDatabase rawDb = SQLiteDatabase.openDatabase(
                application.getDatabasePath("growingio.db").getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor cursor = rawDb.rawQuery("SELECT COUNT(*) FROM " + EventDataTable.TABLE_EVENTS, null)) {
            Truth.assertThat(cursor.moveToFirst()).isTrue();
            Truth.assertThat(cursor.getInt(0)).isEqualTo(1);
        }

        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();

        // 缺列未恢复时确认返回失败、触发 backoff 且终止发送
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).isEmpty();
        Object sendHandler = ReflectionHelpers.getField(eventSenderProvider, "sendHandler");
        Truth.assertThat((Boolean) ReflectionHelpers.callInstanceMethod(sendHandler, "isNotBackoffState")).isFalse();

        // 故障解除后，同一 SQLiteOpenHelper 下次访问自动重走 onOpen 自愈补列
        failColumnMigration[0] = false;
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("legacy-before-migration", generatedDeviceId);
        Truth.assertThat((Boolean) ReflectionHelpers.callInstanceMethod(sendHandler, "isNotBackoffState")).isTrue();
    }

    @Test
    public void preIdentifyWritesRecoverAutomaticallyAfterColumnMigrationFailure() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();

        contentProvider.dbHelper.close();
        application.deleteDatabase("growingio.db");
        SQLiteDatabase oldDb = application.openOrCreateDatabase("growingio.db", Context.MODE_PRIVATE, null);
        oldDb.execSQL("CREATE TABLE IF NOT EXISTS " + EventDataTable.TABLE_EVENTS + "("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "_created INTEGER NOT NULL,"
                + "_modified INTEGER NOT NULL,"
                + "_data BLOB NOT NULL,"
                + "_event_type TEXT NOT NULL,"
                + "_policy INTEGER NOT NULL);");
        oldDb.setVersion(1);
        oldDb.close();

        final boolean[] failColumnMigration = {true};
        contentProvider.dbHelper = new EventDataSQLiteOpenHelper(application) {
            @Override
            protected void ensureForceLoginPendingColumn(SQLiteDatabase db) {
                if (failColumnMigration[0]) {
                    throw new SQLiteException("transient migration failure");
                }
                super.ensureForceLoginPendingColumn(db);
            }
        };

        // 1. 首次打开旧库补列失败：待确认事件 fail-closed 拒绝写入，且连接不被缓存
        eventSenderProvider.cacheEvent(customEvent("dropped-during-failure"));
        try (SQLiteDatabase rawDb = SQLiteDatabase.openDatabase(
                application.getDatabasePath("growingio.db").getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor cursor = rawDb.rawQuery("SELECT COUNT(*) FROM " + EventDataTable.TABLE_EVENTS, null)) {
            Truth.assertThat(cursor.moveToFirst()).isTrue();
            Truth.assertThat(cursor.getInt(0)).isEqualTo(0);
        }

        // 2. 解除故障，保持当前进程且不调用 identify：新产生的待确认事件写入时自动触发 onOpen 补列并成功落库
        failColumnMigration[0] = false;
        eventSenderProvider.cacheEvent(customEvent("recovered-before-identify"));
        Truth.assertThat(pendingFlags()).containsExactly(1);
        Truth.assertThat(storedJsonDeviceIds()).containsExactly("recovered-before-identify", generatedDeviceId);

        // 3. 随后 identify 后可正常确认为 visitor-A 并上报
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("recovered-before-identify", "visitor-A");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void indexCreationFailureDoesNotBreakPendingConfirmation() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        contentProvider.dbHelper.close();
        application.deleteDatabase("growingio.db");
        contentProvider.dbHelper = new EventDataSQLiteOpenHelper(application) {
            @Override
            protected void ensureForceLoginPendingIndex(SQLiteDatabase db) {
                throw new SQLiteException("simulated index creation failure");
            }
        };

        eventSenderProvider.cacheEvent(customEvent("pending-without-index"));
        Truth.assertThat(pendingFlags()).containsExactly(1);

        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-no-index")).isTrue();
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("pending-without-index", "visitor-no-index");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void pendingRowInsertedBetweenConfirmAndQuerySurvivesDeleteAndFailureUpdate() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        CustomEvent racePending1 = customEvent("race-pending-1");
        CustomEvent racePending2 = customEvent("race-pending-2");
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();
        CustomEvent confirmed1 = customEvent("confirmed-1");
        CustomEvent confirmed2 = customEvent("confirmed-2");

        // 1. 发送失败降级路径（updateEventsWhenSendFailed）：较小 _id 的 pending=1 行不被查询、不被上传、不被改成 UNDELIVERED
        List<byte[]> failedRequests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            failedRequests.add(events);
            return new SendResponse(503, 1000L);
        });
        contentProvider.runBeforeNextQueryForPolicy(confirmed1.getSendPolicy(), () -> {
            insertStoredEvent(racePending1, "TRACK", true);
            insertStoredEvent(confirmed1, "TRACK", false);
        });
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(failedRequests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(failedRequests.get(0))).containsExactly("confirmed-1", "visitor-A");
        try (Cursor cursor = contentProvider.dbHelper.getReadableDatabase().query(
                EventDataTable.TABLE_EVENTS,
                new String[]{EventDataTable.COLUMN_EVENT_TYPE, EventDataTable.COLUMN_FORCE_LOGIN_PENDING, EventDataTable.COLUMN_DATA},
                null, null, null, null, EventDataTable.COLUMN_ID + " ASC")) {
            Truth.assertThat(cursor.getCount()).isEqualTo(2);
            Truth.assertThat(cursor.moveToFirst()).isTrue();
            Truth.assertThat(cursor.getString(0)).isEqualTo("TRACK");
            Truth.assertThat(cursor.getInt(1)).isEqualTo(1);
            Truth.assertThat(new JSONObject(new String(cursor.getBlob(2), StandardCharsets.UTF_8)).getString("deviceId"))
                    .isEqualTo(generatedDeviceId);
            Truth.assertThat(cursor.moveToNext()).isTrue();
            Truth.assertThat(cursor.getString(0)).isEqualTo("UNDELIVERED");
            Truth.assertThat(cursor.getInt(1)).isEqualTo(0);
        }

        // 2. 发送成功删除路径（removeEvents）：较小 _id 的 pending=1 行不被范围误删，并在下一轮确认后以 visitor-A 上传
        eventSenderProvider.removeAllEvents();
        List<byte[]> succeededRequests = new ArrayList<>();
        final boolean[] checkedAfterDelete = {false};
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            succeededRequests.add(events);
            return new SendResponse(204, 1000L);
        });
        contentProvider.runBeforeNextQueryForPolicy(confirmed2.getSendPolicy(), () -> {
            insertStoredEvent(racePending2, "TRACK", true);
            insertStoredEvent(confirmed2, "TRACK", false);
        });
        contentProvider.afterNextDelete = () -> {
            checkedAfterDelete[0] = true;
            Truth.assertThat(pendingFlags()).containsExactly(1);
            try {
                Truth.assertThat(storedJsonDeviceIds()).containsExactly("race-pending-2", generatedDeviceId);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(checkedAfterDelete[0]).isTrue();
        Truth.assertThat(succeededRequests).hasSize(2);
        Truth.assertThat(jsonDeviceIds(succeededRequests.get(0))).containsExactly("confirmed-2", "visitor-A");
        Truth.assertThat(jsonDeviceIds(succeededRequests.get(1))).containsExactly("race-pending-2", "visitor-A");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void trailingPendingRowOfDifferentTypeDoesNotBlockConfirmedEvents() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        CustomEvent tailPendingAutotrack = customEvent("tail-pending-autotrack");
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();
        CustomEvent confirmedTrack = customEvent("confirmed-track");

        // 直接验证查询层：表尾最大 _id 为 AUTOTRACK 的 pending=1 时，不阻塞前面已确认的 TRACK 事件
        insertStoredEvent(confirmedTrack, "TRACK", false);
        insertStoredEvent(tailPendingAutotrack, "AUTOTRACK", true);
        EventDbResult directQuery = queryEvents(confirmedTrack);
        Truth.assertThat(directQuery.isSuccess()).isTrue();
        Truth.assertThat(directQuery.getSum()).isEqualTo(1);
        Truth.assertThat(directQuery.getEventType()).isEqualTo("TRACK");
        Truth.assertThat(jsonDeviceIds(directQuery.getData())).containsExactly("confirmed-track", "visitor-A");

        // 再通过确认后、查询前钩子验证完整发送链路
        eventSenderProvider.removeAllEvents();
        insertStoredEvent(confirmedTrack, "TRACK", false);
        contentProvider.runBeforeNextQueryForPolicy(confirmedTrack.getSendPolicy(),
                () -> insertStoredEvent(tailPendingAutotrack, "AUTOTRACK", true));
        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(requests).hasSize(2);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("confirmed-track", "visitor-A");
        Truth.assertThat(jsonDeviceIds(requests.get(1))).containsExactly("tail-pending-autotrack", "visitor-A");
        Truth.assertThat(pendingFlags()).isEmpty();
    }

    @Test
    public void queryEventsAndDeleteSkipsPendingRowsWithoutDeletingThem() throws Exception {
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        String generatedDeviceId = context.getDeviceInfoProvider().getDeviceId();
        CustomEvent pendingFirst = customEvent("pending-first");
        CustomEvent pendingTailOther = customEvent("pending-tail-other");
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(forceLoginProvider.identify("visitor-A")).isTrue();
        CustomEvent confirmedMiddle = customEvent("confirmed-middle");

        insertStoredEvent(pendingFirst, "TRACK", true);
        insertStoredEvent(confirmedMiddle, "TRACK", false);
        insertStoredEvent(pendingTailOther, "AUTOTRACK", true);

        EventDbResult result = eventSenderProvider.getGEventsFromPolicy(confirmedMiddle.getSendPolicy());
        Truth.assertThat(result.isSuccess()).isTrue();
        Truth.assertThat(result.getSum()).isEqualTo(1);
        Truth.assertThat(jsonDeviceIds(result.getData())).containsExactly("confirmed-middle", "visitor-A");
        Truth.assertThat(pendingFlags()).containsExactly(1, 1).inOrder();
        Truth.assertThat(storedJsonDeviceIds())
                .containsExactly("pending-first", generatedDeviceId, "pending-tail-other", generatedDeviceId);
    }

    @Test
    public void disabledForceLoginSkipsAfterSuccessAndResetsOnModeChange() throws Exception {
        ForceLoginProvider initialProvider = context.getProvider(ForceLoginProvider.class);
        Truth.assertThat(initialProvider.identify("visitor-A")).isTrue();

        restartTracker();
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        eventSenderProvider.cacheEvent(customEvent("legacy-pending"));
        Truth.assertThat(pendingFlags()).containsExactly(1);

        restartTracker(false);
        context.getRegistry().register(EventFormatData.class, EventByteArray.class, new JsonDataLoader.Factory());
        ModelLoader<EventDatabase, EventDbResult> delegate =
                context.getRegistry().getModelLoader(EventDatabase.class, EventDbResult.class);
        final int[] confirmCalls = {0};
        final boolean[] failConfirm = {true};
        context.getRegistry().register(EventDatabase.class, EventDbResult.class, () -> model -> {
            if (model.getDbOp() == EventDatabase.DATABASE_OP_CONFIRM_PENDING_EVENTS) {
                confirmCalls[0]++;
                if (failConfirm[0]) {
                    return new ModelLoader.LoadData<>(new DataFetcher<EventDbResult>() {
                        @Override
                        public EventDbResult executeData() {
                            return new EventDbResult(false);
                        }

                        @Override
                        public Class<EventDbResult> getDataClass() {
                            return EventDbResult.class;
                        }
                    });
                }
            }
            return delegate.buildLoadData(model);
        });

        List<byte[]> requests = new ArrayList<>();
        eventSenderProvider.setEventNetSender((events, mediaType) -> {
            requests.add(events);
            return new SendResponse(204, 1000L);
        });

        // 1. 首次确认失败：不置跳过标志位，进入 backoff，且不发出未确认数据
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(confirmCalls[0]).isEqualTo(1);
        Truth.assertThat(requests).isEmpty();
        Truth.assertThat(pendingFlags()).containsExactly(1);
        Object sendHandler = ReflectionHelpers.getField(eventSenderProvider, "sendHandler");
        Truth.assertThat((Boolean) ReflectionHelpers.callInstanceMethod(sendHandler, "isNotBackoffState")).isFalse();

        // 2. 重试确认成功：同一次 sendEvents 多策略查询及后续发送均跳过重复确认
        failConfirm[0] = false;
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(confirmCalls[0]).isEqualTo(2);
        Truth.assertThat(requests).hasSize(1);
        Truth.assertThat(jsonDeviceIds(requests.get(0))).containsExactly("legacy-pending", "visitor-A");

        eventSenderProvider.cacheEvent(customEvent("steady-disabled"));
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(confirmCalls[0]).isEqualTo(2);
        Truth.assertThat(requests).hasSize(2);
        Truth.assertThat(jsonDeviceIds(requests.get(1))).containsExactly("steady-disabled", "visitor-A");

        // 3. 运行期切换过 forceLogin（即使开启期间未触发 sendEvents）：切回 false 后不能复用旧跳过状态
        CoreConfiguration core = context.getConfigurationProvider().core();
        core.setForceLogin(true);
        CustomEvent createdWhileEnabled = customEvent("created-while-enabled");
        Truth.assertThat(createdWhileEnabled.isForceLoginPending()).isTrue();
        eventSenderProvider.cacheEvent(createdWhileEnabled);
        Truth.assertThat(pendingFlags()).containsExactly(1);
        core.setForceLogin(false);

        eventSenderProvider.sendEvents(false);
        Truth.assertThat(confirmCalls[0]).isEqualTo(3);
        Truth.assertThat(requests).hasSize(3);
        Truth.assertThat(jsonDeviceIds(requests.get(2))).containsExactly("created-while-enabled", "visitor-A");

        eventSenderProvider.cacheEvent(customEvent("after-mode-reset"));
        eventSenderProvider.sendEvents(false);
        Truth.assertThat(confirmCalls[0]).isEqualTo(3);
        Truth.assertThat(requests).hasSize(4);
        Truth.assertThat(jsonDeviceIds(requests.get(3))).containsExactly("after-mode-reset", "visitor-A");
    }

    private CountDownLatch afterIdentifyWork() {
        CountDownLatch sent = new CountDownLatch(1);
        Handler sender = ReflectionHelpers.getField(eventSenderProvider, "sendHandler");
        TrackMainThread.trackMain().postActionToTrackMain(() -> sender.post(sent::countDown));
        return sent;
    }

    private List<Integer> pendingFlags() {
        List<Integer> flags = new ArrayList<>();
        try (Cursor cursor = contentProvider.dbHelper.getReadableDatabase().query(EventDataTable.TABLE_EVENTS,
                new String[]{EventDataTable.COLUMN_FORCE_LOGIN_PENDING}, null, null, null, null, EventDataTable.COLUMN_ID)) {
            while (cursor.moveToNext()) {
                flags.add(cursor.getInt(0));
            }
        }
        return flags;
    }

    private long insertPendingEvent(byte[] data, int policy) {
        return contentProvider.dbHelper.getWritableDatabase().insertOrThrow(EventDataTable.TABLE_EVENTS, null,
                EventDataTable.putValues(data, "TRACK", policy, true));
    }

    private long insertStoredEvent(CustomEvent event, String dbEventType, boolean pending) {
        byte[] data = EventBuilderProvider.toJson(event).toString().getBytes(StandardCharsets.UTF_8);
        return contentProvider.dbHelper.getWritableDatabase().insertOrThrow(EventDataTable.TABLE_EVENTS, null,
                EventDataTable.putValues(data, dbEventType, event.getSendPolicy(), pending));
    }

    private Map<String, String> storedJsonDeviceIds() throws Exception {
        Map<String, String> result = new HashMap<>();
        try (Cursor cursor = contentProvider.dbHelper.getReadableDatabase().query(EventDataTable.TABLE_EVENTS,
                new String[]{EventDataTable.COLUMN_DATA}, null, null, null, null, EventDataTable.COLUMN_ID + " ASC")) {
            while (cursor.moveToNext()) {
                JSONObject event = new JSONObject(new String(cursor.getBlob(0), StandardCharsets.UTF_8));
                result.put(event.optString("eventName", event.getString("eventType")), event.getString("deviceId"));
            }
        }
        return result;
    }

    private interface DeviceIdsDecoder {
        Map<String, String> decode(byte[] data) throws Exception;
    }

    public static class TestEventDataContentProvider extends EventDataContentProvider {
        final CountDownLatch insertStarted = new CountDownLatch(1);
        final CountDownLatch finishInsert = new CountDownLatch(1);
        volatile boolean pausePendingInsert;
        volatile int beforeNextQueryPolicy = -1;
        volatile Runnable beforeNextQuery;
        volatile Runnable afterNextDelete;

        void runBeforeNextQueryForPolicy(int policy, Runnable action) {
            this.beforeNextQueryPolicy = policy;
            this.beforeNextQuery = action;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            Runnable hook = beforeNextQuery;
            if (hook != null && selection != null
                    && selection.contains(EventDataTable.COLUMN_POLICY + "=" + beforeNextQueryPolicy)) {
                beforeNextQuery = null;
                beforeNextQueryPolicy = -1;
                hook.run();
            }
            return super.query(uri, projection, selection, selectionArgs, sortOrder);
        }

        @Override
        public int delete(Uri uri, String selection, String[] selectionArgs) {
            int deleted = super.delete(uri, selection, selectionArgs);
            Runnable hook = afterNextDelete;
            if (hook != null) {
                afterNextDelete = null;
                hook.run();
            }
            return deleted;
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            if (pausePendingInsert && values.containsKey(EventDataTable.COLUMN_FORCE_LOGIN_PENDING)) {
                insertStarted.countDown();
                try {
                    if (!finishInsert.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to insert the pending event");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return super.insert(uri, values);
        }
    }

    /**
     * 未开启强制登录时构建的事件，模拟老版本 SDK 或此前启动已确认身份的事件
     */
    private CustomEvent legacyEvent(String eventName) {
        CoreConfiguration core = context.getConfigurationProvider().core();
        core.setForceLogin(false);
        try {
            return customEvent(eventName);
        } finally {
            core.setForceLogin(true);
        }
    }

    private Map<String, String> jsonDeviceIds(byte[] data) throws Exception {
        Map<String, String> result = new HashMap<>();
        JSONArray events = new JSONArray(new String(data));
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.getJSONObject(i);
            result.put(event.optString("eventName", event.getString("eventType")), event.getString("deviceId"));
        }
        return result;
    }

    private Map<String, String> protobufDeviceIds(byte[] data) throws Exception {
        Map<String, String> result = new HashMap<>();
        EventV3Protocol.EventV3List list = EventV3Protocol.EventV3List.parseFrom(data);
        for (EventV3Protocol.EventV3Dto event : list.getValuesList()) {
            result.put(event.getEventName(), event.getDeviceId());
        }
        return result;
    }

    private CustomEvent customEvent(String eventName) {
        CustomEvent.Builder builder = new CustomEvent.Builder().setEventName(eventName);
        builder.readPropertyInTrackThread(context);
        return builder.build();
    }

    private EventDbResult queryEvents(CustomEvent event) {
        ModelLoader<EventDatabase, EventDbResult> modelLoader =
                context.getRegistry().getModelLoader(EventDatabase.class, EventDbResult.class);
        return modelLoader.buildLoadData(EventDatabase.query(event.getSendPolicy(), 10)).fetcher.executeData();
    }
}
