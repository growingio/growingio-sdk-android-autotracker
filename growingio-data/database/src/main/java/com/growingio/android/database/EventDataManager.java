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
package com.growingio.android.database;

import android.annotation.SuppressLint;
import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteFullException;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;
import android.os.RemoteException;
import android.util.LongSparseArray;

import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.events.AutotrackEventType;
import com.growingio.android.sdk.track.events.TrackEventType;
import com.growingio.android.sdk.track.events.base.BaseEvent;
import com.growingio.android.sdk.track.log.Logger;
import com.growingio.android.sdk.track.middleware.format.EventByteArray;
import com.growingio.android.sdk.track.middleware.EventDbResult;
import com.growingio.android.sdk.track.middleware.format.EventFormatData;
import com.growingio.android.sdk.track.middleware.GEvent;
import com.growingio.android.sdk.track.modelloader.ModelLoader;
import com.growingio.android.sdk.track.providers.ForceLoginProvider;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static com.growingio.android.database.EventDataTable.COLUMN_DATA;
import static com.growingio.android.database.EventDataTable.COLUMN_FORCE_LOGIN_PENDING;
import static com.growingio.android.database.EventDataTable.COLUMN_EVENT_TYPE;
import static com.growingio.android.database.EventDataTable.COLUMN_ID;
import static com.growingio.android.database.EventDataTable.COLUMN_POLICY;
import static com.growingio.android.database.EventDataTable.TABLE_EVENTS;

public class EventDataManager {
    private static final String TAG = "EventDataManager";

    private static final long EVENT_VALID_PERIOD_MILLS = 24 * 60 * 60_000L;
    private static final int EVENT_DATA_MAX_SIZE = 2 * 1000 * 1024; // 2M
    // Leave room under the CursorWindow limit for up to 1000 UTF-16 units of escaped visitor ID.
    private static final int MAX_STORED_EVENT_SIZE = EVENT_DATA_MAX_SIZE + 8 * 1024;
    private static final Object PENDING_INSERT_LOCK = new Object();
    private static final String CONFIRM_PENDING_EVENT = "UPDATE " + TABLE_EVENTS + " SET " + COLUMN_DATA
            + "=?, " + COLUMN_FORCE_LOGIN_PENDING + "=0 WHERE " + COLUMN_ID + "=? AND " + COLUMN_FORCE_LOGIN_PENDING + "=1";
    private static final String DELETE_PENDING_EVENT = "DELETE FROM " + TABLE_EVENTS
            + " WHERE " + COLUMN_ID + "=? AND " + COLUMN_FORCE_LOGIN_PENDING + "=1";
    private static final String CONFIRMED_EVENT_SELECTION = COLUMN_FORCE_LOGIN_PENDING + "=0";

    private final TrackerContext context;
    private final String eventsInfoAuthority;
    private boolean ignoreOperations = false;

    EventDataManager(TrackerContext context) {
        this.context = context;
        eventsInfoAuthority = context.getPackageName() + "." + EventDataContentProvider.CONTENT_PROVIDER_NAME;

        DeprecatedEventSQLite deprecatedEventSQLite = new DeprecatedEventSQLite(context, this);
        deprecatedEventSQLite.migrateEvents();

        // when sdk start,removeOverdueEvents
        int day = context.getConfigurationProvider().core().getDataValidityPeriod();
        removeOverdueEvents(day);
    }

    private EventByteArray formatData(EventFormatData data) {
        ModelLoader<EventFormatData, EventByteArray> modelLoader = getEventFormatter();
        if (modelLoader == null) {
            Logger.e(TAG, "please register eventformat component first");
            return null;
        }
        ModelLoader.LoadData<EventByteArray> loadData = modelLoader.buildLoadData(data);
        return loadData.fetcher.executeData();
    }

    private ModelLoader<EventFormatData, EventByteArray> getEventFormatter() {
        return context.getRegistry().getModelLoader(EventFormatData.class, EventByteArray.class);
    }

    int insertEvents(List<GEvent> events) {
        int count = 0;
        for (GEvent event : events) {
            Uri uri = insertEvent(event);
            if (uri != null) count++;
        }
        return count;
    }

    Uri insertEvent(GEvent gEvent) {
        if (ignoreOperations) {
            return null;
        }

        try {
            ContentResolver contentResolver = context.getContentResolver();
            Uri uri = getContentUri();

            EventByteArray data = formatData(EventFormatData.format(gEvent));
            if (data != null && data.getBodyData() != null) {
                if (data.getBodyData().length > EVENT_DATA_MAX_SIZE) {
                    // SQLiteBlobTooBigException: Row too big to fit into CursorWindow
                    // cursor window default is 2M, so we should limit the data size
                    Logger.e(TAG, "event data is too large, ignore it.");
                    return null;
                }
                boolean forceLoginPending = gEvent instanceof BaseEvent && ((BaseEvent) gEvent).isForceLoginPending();
                ContentValues contentValues = EventDataTable.putValues(data.getBodyData(), getDatabaseEventType(gEvent), gEvent.getSendPolicy(), forceLoginPending);
                return forceLoginPending ? insertPendingEvent(contentResolver, uri, contentValues) : contentResolver.insert(uri, contentValues);
            }
        } catch (SQLiteFullException e) {
            onDiskFull(e);
        } catch (Exception e) {
            // https://issuetracker.google.com/issues/37124513
            Logger.e(TAG, e, "insertEvent failed");
        }
        return null;
    }

    private Uri insertPendingEvent(ContentResolver resolver, Uri uri, ContentValues values) {
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        String deviceId;
        synchronized (PENDING_INSERT_LOCK) {
            deviceId = forceLoginProvider.eventConfirmedDeviceId();
            if (deviceId == null) {
                return resolver.insert(uri, values);
            }
        }
        byte[] updated = replaceStoredDeviceId(getEventFormatter(), values.getAsByteArray(COLUMN_DATA), deviceId);
        if (updated != null) {
            values.put(COLUMN_DATA, updated);
            values.remove(COLUMN_FORCE_LOGIN_PENDING);
        }
        return resolver.insert(uri, values);
    }

    boolean confirmPendingEvents() {
        if (ignoreOperations) {
            return false;
        }
        // Wait for writes that started with the generated ID before taking the database snapshot.
        synchronized (PENDING_INSERT_LOCK) {
            ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(eventsInfoAuthority);
            try {
                ContentProvider localProvider = client != null ? client.getLocalContentProvider() : null;
                if (localProvider instanceof EventDataContentProvider) {
                    return confirmPendingEvents(((EventDataContentProvider) localProvider).dbHelper);
                }
                try (EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(context)) {
                    return confirmPendingEvents(helper);
                }
            } catch (SQLiteFullException e) {
                onDiskFull(e);
                return false;
            } catch (RuntimeException e) {
                Logger.e(TAG, e, "failed to confirm pending event device IDs");
                return false;
            } finally {
                releaseClient(client);
            }
        }
    }

    private boolean confirmPendingEvents(EventDataSQLiteOpenHelper helper) {
        if (!helper.ensureForceLoginPendingColumnReady()) {
            Logger.e(TAG, "force login pending column is not ready, abort confirming pending events");
            return false;
        }
        SQLiteDatabase db = helper.getWritableDatabase();
        try (Cursor pending = db.rawQuery("SELECT 1 FROM " + TABLE_EVENTS
                + " WHERE " + COLUMN_FORCE_LOGIN_PENDING + "=1 LIMIT 1", null)) {
            if (!pending.moveToFirst()) {
                return true;
            }
        }
        ModelLoader<EventFormatData, EventByteArray> formatter = getEventFormatter();
        if (formatter == null) {
            throw new IllegalStateException("Missing event formatter for pending event device IDs");
        }
        ForceLoginProvider forceLoginProvider = context.getProvider(ForceLoginProvider.class);
        String deviceId = forceLoginProvider.currentDeviceId();
        db.beginTransaction();
        try (SQLiteStatement update = db.compileStatement(CONFIRM_PENDING_EVENT);
             SQLiteStatement delete = db.compileStatement(DELETE_PENDING_EVENT)) {
            confirmStoredEvents(db, update, delete, formatter, deviceId);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return true;
    }

    private void confirmStoredEvents(SQLiteDatabase db, SQLiteStatement update, SQLiteStatement delete,
                                     ModelLoader<EventFormatData, EventByteArray> formatter, String deviceId) {
        long lastId = 0;
        while (true) {
            LongSparseArray<byte[]> rows = new LongSparseArray<>();
            int bytes = 0;
            // Read a bounded page before changing the rows matched by the cursor.
            try (Cursor cursor = db.query(TABLE_EVENTS, new String[]{COLUMN_ID, COLUMN_DATA},
                    COLUMN_FORCE_LOGIN_PENDING + "=1 AND " + COLUMN_ID + ">?",
                    new String[]{Long.toString(lastId)}, null, null, COLUMN_ID + " ASC", "100")) {
                while (cursor.moveToNext()) {
                    byte[] data = cursor.getBlob(1);
                    if (rows.size() > 0 && bytes + data.length > EVENT_DATA_MAX_SIZE) {
                        break;
                    }
                    lastId = cursor.getLong(0);
                    rows.append(lastId, data);
                    bytes += data.length;
                }
            }
            if (rows.size() == 0) {
                return;
            }
            for (int i = 0; i < rows.size(); i++) {
                confirmPendingRow(update, delete, formatter, rows.keyAt(i), rows.valueAt(i), deviceId);
            }
        }
    }

    private static byte[] replaceStoredDeviceId(ModelLoader<EventFormatData, EventByteArray> formatter,
                                                byte[] data, String deviceId) {
        if (formatter == null) {
            throw new IllegalStateException("Missing event formatter for pending event device IDs");
        }
        return formatter.buildLoadData(EventFormatData.replaceDeviceId(data, deviceId)).fetcher.executeData().getBodyData();
    }

    private void confirmPendingRow(SQLiteStatement update, SQLiteStatement delete,
                                   ModelLoader<EventFormatData, EventByteArray> formatter,
                                   long rowId, byte[] data, String deviceId) {
        byte[] updated = replaceStoredDeviceId(formatter, data, deviceId);
        if (updated == null) {
            Logger.e(TAG, "pending event data is malformed, delete it.");
            delete.bindLong(1, rowId);
            if (delete.executeUpdateDelete() != 1) {
                throw new SQLException("Pending event changed before malformed data was deleted");
            }
            return;
        }
        update.bindBlob(1, updated);
        update.bindLong(2, rowId);
        if (update.executeUpdateDelete() != 1) {
            throw new SQLException("Pending event changed before its device ID was saved");
        }
    }

    int removeOverdueEvents(int day) {
        if (ignoreOperations) {
            return -1;
        }
        try {
            long current = System.currentTimeMillis();
            if (day > 30) day = 30;
            if (day < 3) day = 3;
            long sevenDayAgo = current - day * EVENT_VALID_PERIOD_MILLS;

            ContentResolver contentResolver = context.getContentResolver();
            Uri uri = getContentUri();
            return contentResolver.delete(uri, EventDataTable.COLUMN_CREATE_TIME + "<=" + sevenDayAgo, null);
        } catch (SQLiteFullException e) {
            onDiskFull(e);
            return -1;
        } catch (Exception e) {
            Logger.e(TAG, e, "removeOverdueEvents failed");
            return -1;
        }
    }

    private boolean ensureForceLoginPendingColumnReady(ContentProviderClient client) {
        ContentProvider localProvider = client != null ? client.getLocalContentProvider() : null;
        if (localProvider instanceof EventDataContentProvider) {
            return ((EventDataContentProvider) localProvider).dbHelper.ensureForceLoginPendingColumnReady();
        }
        try (EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(context)) {
            return helper.ensureForceLoginPendingColumnReady();
        }
    }

    void queryEvents(int policy, int limit, EventDbResult dbResult) {
        // query 判断磁盘空间是否已满，避免ignoreOperations的情况下，重复发送同一事件
        if (ignoreOperations) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            return;
        }
        List<byte[]> queryList = new ArrayList<>();
        ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(eventsInfoAuthority);
        try {
            if (!ensureForceLoginPendingColumnReady(client)) {
                Logger.e(TAG, "force login pending column is not ready, abort querying events");
                dbResult.setSum(0);
                dbResult.setSuccess(false);
                return;
            }
            int count = 0;
            int dataSize = 0;
            try (Cursor cursor = queryEvents(client, policy, limit)) {
                while (cursor.moveToNext()) {
                    count++;
                    String eventType = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_EVENT_TYPE));
                    dbResult.setEventType(eventType);
                    byte[] data = cursor.getBlob(cursor.getColumnIndexOrThrow(COLUMN_DATA));
                    long rowId = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_ID));
                    if (data != null && data.length <= MAX_STORED_EVENT_SIZE) {
                        dataSize += data.length;
                        if (!queryList.isEmpty() && dataSize > EVENT_DATA_MAX_SIZE) {
                            break;
                        }
                        queryList.add(data);
                        dbResult.setLastId(rowId);
                    } else {
                        Logger.e(TAG, "event data is too large or null, delete it.");
                        removeEventById(client, rowId);
                    }
                }
            }
            EventByteArray result = formatData(EventFormatData.merge(queryList));
            if (result != null && result.getBodyData() != null) {
                dbResult.setSum(count);
                dbResult.setSuccess(true);
                dbResult.setData(result.getBodyData());
                dbResult.setMediaType(result.getMediaType());
            }
        } catch (SQLiteFullException e) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            onDiskFull(e);
        } catch (Throwable t) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            Logger.e(TAG, t, t.getMessage());
        } finally {
            releaseClient(client);
        }
    }

    private static void releaseClient(ContentProviderClient client) {
        if (client != null) {
            try {
                client.release();
            } catch (NullPointerException ignored) {
                // Binder connection already null
            }
        }
    }

    void queryEventsAndDelete(int policy, int limit, EventDbResult dbResult) {
        if (ignoreOperations) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            return;
        }
        ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(eventsInfoAuthority);
        List<byte[]> queryList = new ArrayList<>();
        try {
            if (!ensureForceLoginPendingColumnReady(client)) {
                Logger.e(TAG, "force login pending column is not ready, abort queryEventsAndDelete");
                dbResult.setSum(0);
                dbResult.setSuccess(false);
                return;
            }
            try (Cursor cursor = queryEvents(client, policy, limit)) {
                int count = 0;
                double dataSize = 0;
                while (cursor.moveToNext()) {
                    count++;
                    byte[] data = cursor.getBlob(cursor.getColumnIndexOrThrow(COLUMN_DATA));
                    if (data != null && data.length <= MAX_STORED_EVENT_SIZE) {
                        dataSize += data.length;
                        if (!queryList.isEmpty() && dataSize > EVENT_DATA_MAX_SIZE) {
                            break;
                        }
                        queryList.add(data);
                        long lastId = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_ID));
                        dbResult.setLastId(lastId);
                    }
                    long delId = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_ID));
                    removeEventById(client, delId);
                }
                EventByteArray result = formatData(EventFormatData.merge(queryList));
                if (result != null && result.getBodyData() != null) {
                    dbResult.setSum(count);
                    dbResult.setSuccess(true);
                    dbResult.setData(result.getBodyData());
                    dbResult.setMediaType(result.getMediaType());
                }
            }
        } catch (SQLiteFullException e) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            onDiskFull(e);
        } catch (Throwable t) {
            dbResult.setSum(0);
            dbResult.setSuccess(false);
            Logger.e(TAG, t, t.getMessage());
        } finally {
            releaseClient(client);
        }
    }

    int updateEventsWhenSendFailed(long lastId, String eventType) {
        if (ignoreOperations) {
            return -1;
        }
        if (eventType.equals(UNDELIVERED_EVENT_TYPE)) {
            //does not need to be updated
            return 0;
        }
        ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(eventsInfoAuthority);
        try {
            if (!ensureForceLoginPendingColumnReady(client)) {
                Logger.e(TAG, "force login pending column is not ready, abort updating events");
                return -1;
            }
            ContentValues contentValues = new ContentValues();
            contentValues.put(COLUMN_EVENT_TYPE, UNDELIVERED_EVENT_TYPE);
            // make event not instant send policy
            contentValues.put(COLUMN_POLICY, GEvent.SEND_POLICY_MOBILE_DATA);
            Uri uri = getContentUri();
            String where = COLUMN_ID + "<=? AND " + COLUMN_EVENT_TYPE + "=? AND " + CONFIRMED_EVENT_SELECTION;
            String[] args = new String[]{String.valueOf(lastId), eventType};
            if (client == null) {
                return context.getContentResolver().update(uri, contentValues, where, args);
            }
            return client.update(uri, contentValues, where, args);
        } catch (SQLiteFullException e) {
            onDiskFull(e);
            return -1;
        } catch (Exception e) {
            Logger.e(TAG, e, "updateEvents failed");
            return -1;
        } finally {
            releaseClient(client);
        }
    }

    @SuppressLint("Recycle")
    private Cursor queryEvents(ContentProviderClient client, int policy, int limit) throws RemoteException {
        Uri uri = getContentUri();
        String subSelect = "SELECT " + COLUMN_EVENT_TYPE
                + " FROM " + TABLE_EVENTS
                + " WHERE " + COLUMN_POLICY + "=" + policy + " AND " + CONFIRMED_EVENT_SELECTION
                + " ORDER BY " + COLUMN_ID + " DESC "
                + " LIMIT 1";
        String sql = "SELECT " + COLUMN_ID + ", " + COLUMN_DATA + ", " + COLUMN_EVENT_TYPE
                + " FROM " + TABLE_EVENTS
                + " WHERE " + COLUMN_EVENT_TYPE + "=(" + subSelect + ") AND " + COLUMN_POLICY + "=" + policy
                + " AND " + CONFIRMED_EVENT_SELECTION
                + " ORDER BY " + COLUMN_ID + " ASC "
                + " LIMIT " + limit + ";";
        if (client == null) {
            ContentResolver contentResolver = context.getContentResolver();
            return contentResolver.query(uri, null, sql, null, "rawQuery");
        } else {
            return client.query(uri, null, sql, null, "rawQuery");
        }
    }

    private void removeEventById(ContentProviderClient client, long id) throws RemoteException {
        Uri uri = getContentUri();
        if (client == null) {
            ContentResolver contentResolver = context.getContentResolver();
            contentResolver.delete(uri, COLUMN_ID + "=?", new String[]{String.valueOf(id)});
        } else {
            client.delete(uri, COLUMN_ID + "=?", new String[]{String.valueOf(id)});
        }
    }

    int removeEvents(long lastId, int policy, String eventType) {
        if (ignoreOperations) {
            return -1;
        }

        ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(eventsInfoAuthority);
        try {
            if (!ensureForceLoginPendingColumnReady(client)) {
                Logger.e(TAG, "force login pending column is not ready, abort removing events");
                return -1;
            }
            Uri uri = getContentUri();
            String where = COLUMN_ID + "<=? AND " + COLUMN_EVENT_TYPE + "=? AND " + COLUMN_POLICY + "=? AND "
                    + CONFIRMED_EVENT_SELECTION;
            String[] args = new String[]{String.valueOf(lastId), eventType, String.valueOf(policy)};
            if (client == null) {
                return context.getContentResolver().delete(uri, where, args);
            }
            return client.delete(uri, where, args);
        } catch (SQLiteFullException e) {
            onDiskFull(e);
            return -1;
        } catch (Exception e) {
            Logger.e(TAG, e, "removeEvents failed");
            return -1;
        } finally {
            releaseClient(client);
        }
    }

    // 清库
    void removeAllEvents() {
        if (ignoreOperations) {
            return;
        }

        try {
            ContentResolver contentResolver = context.getContentResolver();
            Uri uri = getContentUri();
            contentResolver.delete(uri, null, null);
            Logger.w(TAG, "removeAllEvents success");
        } catch (SQLiteFullException e) {
            onDiskFull(e);
        } catch (Exception e) {
            Logger.e(TAG, e, "removeAllEvents failed");
        }
    }

    public Uri getContentUri() {
        return Uri.parse("content://" + context.getPackageName() + "." + EventDataContentProvider.CONTENT_PROVIDER_NAME + File.separator + TABLE_EVENTS);
    }

    private void onDiskFull(SQLiteFullException e) {
        Logger.w(TAG, e, "Disk full, all operations will be ignored");
        ignoreOperations = true;
    }


    String getDatabaseEventType(GEvent gEvent) {
        String eventType = gEvent.getEventType();
        switch (eventType) {
            case TrackEventType.VISIT:
            case TrackEventType.ACTIVATE:
            case TrackEventType.REENGAGE:
                return INSTANT_EVENT_TYPE;

            case AutotrackEventType.PAGE:
            case AutotrackEventType.PAGE_ATTRIBUTES:
            case AutotrackEventType.VIEW_CLICK:
            case AutotrackEventType.VIEW_CHANGE:
                return AUTOTRACK_EVENT_TYPE;

            case TrackEventType.CUSTOM:
            case TrackEventType.VISITOR_ATTRIBUTES:
            case TrackEventType.LOGIN_USER_ATTRIBUTES:
            case TrackEventType.CONVERSION_VARIABLES:
                return TRACK_EVENT_TYPE;
            default:
                return OTHER_EVENT_TYPE;
        }
    }

    private static final String INSTANT_EVENT_TYPE = "INSTANT";
    private static final String AUTOTRACK_EVENT_TYPE = "AUTOTRACK";
    private static final String TRACK_EVENT_TYPE = "TRACK";
    private static final String OTHER_EVENT_TYPE = "OTHER";
    private static final String UNDELIVERED_EVENT_TYPE = "UNDELIVERED";
}
