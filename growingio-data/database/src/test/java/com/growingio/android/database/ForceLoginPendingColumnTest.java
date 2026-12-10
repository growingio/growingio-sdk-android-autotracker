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
package com.growingio.android.database;

import android.app.Application;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.net.Uri;

import androidx.test.core.app.ApplicationProvider;

import com.google.common.truth.Truth;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ContentProviderController;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

import static com.growingio.android.database.EventDataTable.COLUMN_FORCE_LOGIN_PENDING;
import static com.growingio.android.database.EventDataTable.INDEX_FORCE_LOGIN_PENDING;
import static com.growingio.android.database.EventDataTable.TABLE_EVENTS;

@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner.class)
public class ForceLoginPendingColumnTest {

    private static final String DATABASE_NAME = "force-login-pending-column.db";

    // 老版本 SDK 创建的表：没有强制登录待确认列
    private static final String OLD_CREATE_TABLE_EVENTS =
            "CREATE TABLE IF NOT EXISTS " + TABLE_EVENTS + "(\n"
                    + "_id INTEGER PRIMARY KEY AUTOINCREMENT,\n"
                    + "_created INTEGER NOT NULL, \n"
                    + "_modified INTEGER NOT NULL, \n"
                    + "_data BLOB NOT NULL, \n"
                    + "_event_type TEXT NOT NULL, \n"
                    + "_policy INTEGER NOT NULL \n"
                    + ");";

    private final Application application = ApplicationProvider.getApplicationContext();

    @Before
    @After
    public void deleteDatabase() {
        application.deleteDatabase(DATABASE_NAME);
        application.deleteDatabase("growingio.db");
    }

    @Test
    public void oldTableGetsColumnWithoutDatabaseVersionChange() {
        SQLiteDatabase oldDb = application.openOrCreateDatabase(DATABASE_NAME, Context.MODE_PRIVATE, null);
        oldDb.execSQL(OLD_CREATE_TABLE_EVENTS);
        oldDb.setVersion(1);
        oldDb.insert(TABLE_EVENTS, null, EventDataTable.putValues(new byte[]{1}, "CUSTOM", 2));
        Truth.assertThat(columns(oldDb)).doesNotContain(COLUMN_FORCE_LOGIN_PENDING);
        Truth.assertThat(indexes(oldDb)).doesNotContain(INDEX_FORCE_LOGIN_PENDING);
        oldDb.close();

        EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(application, DATABASE_NAME);
        SQLiteDatabase db = helper.getWritableDatabase();
        // 不升级数据库版本：onUpgrade 会删表，且老版本 SDK 无法打开更高版本的数据库
        Truth.assertThat(db.getVersion()).isEqualTo(1);
        Truth.assertThat(columns(db)).contains(COLUMN_FORCE_LOGIN_PENDING);
        Truth.assertThat(indexes(db)).contains(INDEX_FORCE_LOGIN_PENDING);
        // 老版本写入的事件按普通事件处理
        Truth.assertThat(pendingFlags(db)).containsExactly(0);

        db.insert(TABLE_EVENTS, null, EventDataTable.putValues(new byte[]{2}, "CUSTOM", 2, true));
        db.insert(TABLE_EVENTS, null, EventDataTable.putValues(new byte[]{3}, "CUSTOM", 2, false));
        Truth.assertThat(pendingFlags(db)).containsExactly(0, 1, 0).inOrder();
        helper.close();

        // 再次打开：列和索引已存在，重复打开幂等，数据保留
        EventDataSQLiteOpenHelper reopened = new EventDataSQLiteOpenHelper(application, DATABASE_NAME);
        SQLiteDatabase reopenedDb = reopened.getWritableDatabase();
        Truth.assertThat(indexes(reopenedDb)).contains(INDEX_FORCE_LOGIN_PENDING);
        Truth.assertThat(pendingFlags(reopenedDb)).containsExactly(0, 1, 0).inOrder();
        reopened.close();
    }

    @Test
    public void newTableContainsColumn() {
        EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(application, DATABASE_NAME);
        SQLiteDatabase db = helper.getWritableDatabase();
        Truth.assertThat(db.getVersion()).isEqualTo(1);
        Truth.assertThat(columns(db)).contains(COLUMN_FORCE_LOGIN_PENDING);
        Truth.assertThat(indexes(db)).contains(INDEX_FORCE_LOGIN_PENDING);
        db.insert(TABLE_EVENTS, null, EventDataTable.putValues(new byte[]{1}, "CUSTOM", 2, true));
        Truth.assertThat(pendingFlags(db)).containsExactly(1);
        helper.close();
    }

    @Test
    public void pendingEventFailsClosedWhenColumnIsMissing() {
        // 1. 低层表写入：缺列时不剥离 pending 标志，返回 -1；普通事件不受影响
        SQLiteDatabase rawOldDb = application.openOrCreateDatabase(DATABASE_NAME, Context.MODE_PRIVATE, null);
        rawOldDb.execSQL(OLD_CREATE_TABLE_EVENTS);
        rawOldDb.setVersion(1);
        Truth.assertThat(EventDataTable.insertEvent(rawOldDb, EventDataTable.putValues(new byte[]{1}, "CUSTOM", 2, true)))
                .isEqualTo(-1L);
        Truth.assertThat(EventDataTable.insertEvent(rawOldDb, EventDataTable.putValues(new byte[]{2}, "CUSTOM", 2, false)))
                .isGreaterThan(0L);
        rawOldDb.close();

        // 2. Provider 写入：补列失败时不缓存残缺连接、显式返回 null（不包装成 .../-1）；故障解除后下次写入自动重走 onOpen 自愈
        ContentProviderController<EventDataContentProvider> controller =
                Robolectric.buildContentProvider(EventDataContentProvider.class);
        ProviderInfo providerInfo = new ProviderInfo();
        providerInfo.authority = application.getPackageName() + "." + EventDataContentProvider.CONTENT_PROVIDER_NAME;
        EventDataContentProvider provider = controller.create(providerInfo).get();
        provider.dbHelper.close();
        final boolean[] failColumn = {true};
        provider.dbHelper = new EventDataSQLiteOpenHelper(application, DATABASE_NAME) {
            @Override
            protected void ensureForceLoginPendingColumn(SQLiteDatabase db) {
                if (failColumn[0]) {
                    throw new SQLiteException("simulated column migration failure");
                }
                super.ensureForceLoginPendingColumn(db);
            }
        };

        Uri uri = Uri.parse("content://" + providerInfo.authority + "/" + TABLE_EVENTS);
        Truth.assertThat(provider.insert(uri, EventDataTable.putValues(new byte[]{3}, "CUSTOM", 2, true))).isNull();

        failColumn[0] = false;
        Uri recoveredInsert = provider.insert(uri, EventDataTable.putValues(new byte[]{4}, "CUSTOM", 2, true));
        Truth.assertThat(recoveredInsert).isNotNull();
        Truth.assertThat(pendingFlags(provider.dbHelper.getReadableDatabase())).containsExactly(0, 1).inOrder();
        provider.shutdown();
    }

    @Test
    public void columnMigrationSelfHealsOnNextAccessAndToleratesIndexFailure() {
        SQLiteDatabase oldDb = application.openOrCreateDatabase(DATABASE_NAME, Context.MODE_PRIVATE, null);
        oldDb.execSQL(OLD_CREATE_TABLE_EVENTS);
        oldDb.setVersion(1);
        oldDb.close();

        final boolean[] failColumn = {true};
        EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(application, DATABASE_NAME) {
            @Override
            protected void ensureForceLoginPendingColumn(SQLiteDatabase db) {
                if (failColumn[0]) {
                    throw new SQLiteException("transient migration failure");
                }
                super.ensureForceLoginPendingColumn(db);
            }

            @Override
            protected void ensureForceLoginPendingIndex(SQLiteDatabase db) {
                throw new SQLiteException("simulated index creation failure");
            }
        };

        try {
            helper.getWritableDatabase();
            Truth.assertWithMessage("expected migration failure to abort open without caching db").fail();
        } catch (SQLiteException expected) {
            // expected: SQLiteOpenHelper closes db and keeps cached connection null
        }

        // 故障解除后，同一 SQLiteOpenHelper 下次访问自动重走 onOpen 补列，且索引失败不影响打开和补列
        failColumn[0] = false;
        SQLiteDatabase healedDb = helper.getWritableDatabase();
        Truth.assertThat(columns(healedDb)).contains(COLUMN_FORCE_LOGIN_PENDING);
        Truth.assertThat(indexes(healedDb)).doesNotContain(INDEX_FORCE_LOGIN_PENDING);
        helper.close();
    }

    @Test
    public void pendingEventKeepsFlagWhenColumnExists() {
        EventDataSQLiteOpenHelper helper = new EventDataSQLiteOpenHelper(application, DATABASE_NAME);
        SQLiteDatabase db = helper.getWritableDatabase();
        Truth.assertThat(EventDataTable.insertEvent(db, EventDataTable.putValues(new byte[]{1}, "CUSTOM", 2, true))).isGreaterThan(0L);
        Truth.assertThat(pendingFlags(db)).containsExactly(1);
        helper.close();
    }

    private List<String> columns(SQLiteDatabase db) {
        List<String> result = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(" + TABLE_EVENTS + ")", null)) {
            int nameIndex = cursor.getColumnIndex("name");
            while (cursor.moveToNext()) {
                result.add(cursor.getString(nameIndex));
            }
        }
        return result;
    }

    private List<String> indexes(SQLiteDatabase db) {
        List<String> result = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("PRAGMA index_list(" + TABLE_EVENTS + ")", null)) {
            int nameIndex = cursor.getColumnIndex("name");
            while (cursor.moveToNext()) {
                result.add(cursor.getString(nameIndex));
            }
        }
        return result;
    }

    private List<Integer> pendingFlags(SQLiteDatabase db) {
        List<Integer> result = new ArrayList<>();
        try (Cursor cursor = db.rawQuery(
                "SELECT " + COLUMN_FORCE_LOGIN_PENDING + " FROM " + TABLE_EVENTS + " ORDER BY _id ASC", null)) {
            while (cursor.moveToNext()) {
                result.add(cursor.getInt(0));
            }
        }
        return result;
    }
}
