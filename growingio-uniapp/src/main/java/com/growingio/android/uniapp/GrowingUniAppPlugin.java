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

import com.growingio.android.sdk.CoreConfiguration;
import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.TrackMainThread;
import com.growingio.android.sdk.track.events.AutotrackEventType;
import com.growingio.android.sdk.track.events.LoginUserAttributesEvent;
import com.growingio.android.sdk.track.events.TrackEventType;
import com.growingio.android.sdk.track.events.base.BaseEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridCustomEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridPageEvent;
import com.growingio.android.sdk.track.events.hybrid.HybridViewElementEvent;
import com.growingio.android.sdk.track.log.Logger;
import com.growingio.android.sdk.track.providers.ConfigurationProvider;
import com.growingio.android.sdk.track.providers.EventBuilderProvider;
import com.growingio.android.sdk.track.providers.UserInfoProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * UniMP 小程序桥接插件，负责白名单鉴权、桥接消息校验与转发至原生 GrowingIO SDK。
 */
public final class GrowingUniAppPlugin {

    private static final String TAG = "GrowingUniAppPlugin";
    static final String BRIDGE_EVENT_NAME = "__gio_unimp_bridge__";

    private static final String KEY_MESSAGE_TYPE = "messageType";
    private static final String KEY_DATA = "data";
    private static final String KEY_DOMAIN = "domain";
    private static final String KEY_PATH = "path";
    private static final String KEY_XPATH = "xpath";
    private static final String KEY_PROTOCOL_TYPE = "protocolType";
    private static final String DEFAULT_PROTOCOL_TYPE = "unimp";
    private static final String KEY_EVENT_NAME = "eventName";
    private static final String KEY_ATTRIBUTES = "attributes";
    private static final String KEY_USER_ID = "userId";
    private static final String KEY_USER_KEY = "userKey";

    private static final Set<String> ALLOWED_EVENT_FIELDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            BaseEvent.EVENT_TYPE,
            KEY_DOMAIN,
            "timestamp",
            KEY_PATH,
            KEY_XPATH,
            KEY_EVENT_NAME,
            KEY_ATTRIBUTES,
            "query",
            "title",
            "referralPage",
            "orientation",
            KEY_PROTOCOL_TYPE,
            "textValue",
            "index",
            "xcontent",
            "xIndex",
            "hyperlink"
    )));

    private static final String MSG_DISPATCH_EVENT = "dispatchEvent";
    private static final String MSG_SET_NATIVE_USER_ID = "setNativeUserId";
    private static final String MSG_SET_NATIVE_USER_ID_AND_USER_KEY = "setNativeUserIdAndUserKey";
    private static final String MSG_CLEAR_NATIVE_USER_ID = "clearNativeUserId";

    private static final int MAX_NESTED_DEPTH = 8;
    static final int MAX_PAYLOAD_LENGTH = 256 * 1024;

    private static volatile Map<String, Boolean> sPermissions = Collections.emptyMap();

    private GrowingUniAppPlugin() {
    }

    /**
     * 配置允许上报的 UniMP 小程序白名单及身份写入权限。
     *
     * @param permissions key 为小程序 appId，value 为是否允许写入原生登录身份与用户属性；
     *                    传入 null 或空 Map 时清空白名单，拒绝所有小程序消息。
     */
    public static void configure(Map<String, Boolean> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            sPermissions = Collections.emptyMap();
            return;
        }
        // 复制为不可变快照并过滤非法 key，避免外部继续修改传入的 Map 影响白名单
        Map<String, Boolean> snapshot = new HashMap<>(permissions.size());
        for (Map.Entry<String, Boolean> entry : permissions.entrySet()) {
            String appId = entry.getKey();
            if (appId != null && !appId.isEmpty()) {
                snapshot.put(appId, Boolean.TRUE.equals(entry.getValue()));
            }
        }
        sPermissions = Collections.unmodifiableMap(snapshot);
    }

    /**
     * 接收宿主从 DCUniMPSDK 回调转发的小程序桥接事件。
     * 仅处理事件名为 {@code __gio_unimp_bridge__} 且 appId 命中白名单的消息，
     * 按 messageType 分发事件上报或原生登录身份操作。
     *
     * @param appId 宿主回调提供的可信小程序 appId，用于白名单校验及事件 domain 覆写
     * @param event 桥接事件名
     * @param data  桥接消息载荷，支持 JSONObject、JSON 字符串或 Map
     */
    public static void onUniMPEvent(String appId, String event, Object data) {
        try {
            // 1. 仅处理约定的桥接事件名，其他宿主事件直接放过
            if (!BRIDGE_EVENT_NAME.equals(event)) {
                return;
            }
            if (appId == null || appId.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP bridge event: appId is empty.");
                return;
            }
            // 2. 校验小程序 appId 白名单，未配置直接丢弃；值决定是否允许写入原生登录身份
            Boolean allowIdentityWrite = sPermissions.get(appId);
            if (allowIdentityWrite == null) {
                Logger.w(TAG, "Dropped UniMP bridge event for appId=" + appId + ": not in whitelist (call GrowingUniAppPlugin.configure first).");
                return;
            }
            // 3. 要求原生 SDK 已完成初始化
            if (!TrackerContext.initializedSuccessfully()) {
                Logger.w(TAG, "Dropped UniMP bridge event for appId=" + appId + ": GrowingIO SDK is not initialized.");
                return;
            }
            TrackerContext trackerContext = UniAppPluginProvider.get().getTrackerContext();
            // 4. 解析外层消息信封（仅读取 messageType 与 data，不修改原对象）
            JSONObject envelope = toJsonObject(data, false);
            if (envelope == null) {
                Logger.w(TAG, "Dropped UniMP bridge event for appId=" + appId + ": invalid or oversized envelope.");
                return;
            }
            String messageType = extractOptionalString(envelope, KEY_MESSAGE_TYPE);
            if (messageType == null || messageType.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP bridge event for appId=" + appId + ": missing messageType.");
                return;
            }
            // 5. 按消息类型分发：事件上报受 dataCollectionEnabled 门控；身份操作受 allowIdentityWrite 门控且不受停采影响
            Object rawPayload = envelope.opt(KEY_DATA);
            if (MSG_DISPATCH_EVENT.equals(messageType)) {
                if (trackerContext != null && !isDataCollectionEnabled(trackerContext)) {
                    Logger.d(TAG, "Dropped UniMP dispatchEvent for appId=" + appId + ": data collection is disabled.");
                    return;
                }
                handleDispatchEvent(appId, allowIdentityWrite, rawPayload);
            } else if (MSG_SET_NATIVE_USER_ID.equals(messageType)) {
                if (allowIdentityWrite) {
                    handleSetNativeUserId(trackerContext, rawPayload);
                } else {
                    Logger.w(TAG, "Blocked " + messageType + " for appId=" + appId + ": allowIdentityWrite is false.");
                }
            } else if (MSG_SET_NATIVE_USER_ID_AND_USER_KEY.equals(messageType)) {
                if (allowIdentityWrite) {
                    handleSetNativeUserIdAndUserKey(trackerContext, rawPayload);
                } else {
                    Logger.w(TAG, "Blocked " + messageType + " for appId=" + appId + ": allowIdentityWrite is false.");
                }
            } else if (MSG_CLEAR_NATIVE_USER_ID.equals(messageType)) {
                if (allowIdentityWrite) {
                    handleClearNativeUserId(trackerContext);
                } else {
                    Logger.w(TAG, "Blocked " + messageType + " for appId=" + appId + ": allowIdentityWrite is false.");
                }
            } else {
                Logger.w(TAG, "Ignored unsupported UniMP messageType=" + messageType + " for appId=" + appId);
            }
        } catch (Throwable t) {
            Logger.e(TAG, "Failed to handle UniMP event", t);
        }
    }

    /**
     * 解析并校验 dispatchEvent 载荷，构造对应事件 Builder 后投递到采集主线程。
     * 仅保留白名单内的事件字段，并统一以宿主提供的可信 appId 覆写 domain。
     */
    private static void handleDispatchEvent(String appId, boolean allowIdentityWrite, Object rawPayload) throws JSONException {
        // 深拷贝事件载荷，避免后续清理空值、裁剪字段或覆写 domain 时修改调用方对象
        JSONObject eventJson = toJsonObject(rawPayload, true);
        if (eventJson == null) {
            Logger.w(TAG, "Dropped UniMP dispatchEvent for appId=" + appId + ": invalid or oversized payload.");
            return;
        }
        sanitizeNullValues(eventJson);

        String eventType = extractOptionalString(eventJson, BaseEvent.EVENT_TYPE);
        if (eventType == null || eventType.isEmpty()) {
            Logger.w(TAG, "Dropped UniMP dispatchEvent for appId=" + appId + ": missing eventType.");
            return;
        }

        // 按事件类型校验必填字段并选择对应 Builder
        BaseEvent.BaseBuilder<?> builder;
        if (AutotrackEventType.PAGE.equals(eventType)) {
            String path = extractOptionalString(eventJson, KEY_PATH);
            if (path == null || path.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP PAGE event for appId=" + appId + ": missing path.");
                return;
            }
            // 未传 protocolType 时默认回填 "unimp"
            String protocolType = extractOptionalString(eventJson, KEY_PROTOCOL_TYPE);
            if (protocolType == null || protocolType.isEmpty()) {
                eventJson.put(KEY_PROTOCOL_TYPE, DEFAULT_PROTOCOL_TYPE);
            }
            builder = new HybridPageEvent.Builder();
        } else if (TrackEventType.CUSTOM.equals(eventType)) {
            String eventName = extractOptionalString(eventJson, KEY_EVENT_NAME);
            if (eventName == null || eventName.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP CUSTOM event for appId=" + appId + ": missing eventName.");
                return;
            }
            builder = new HybridCustomEvent.Builder();
        } else if (AutotrackEventType.VIEW_CLICK.equals(eventType)) {
            String path = extractOptionalString(eventJson, KEY_PATH);
            String xpath = extractOptionalString(eventJson, KEY_XPATH);
            if (path == null || path.isEmpty() || xpath == null || xpath.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP VIEW_CLICK event for appId=" + appId + ": missing path or xpath.");
                return;
            }
            builder = new HybridViewElementEvent.Builder(AutotrackEventType.VIEW_CLICK);
        } else if (AutotrackEventType.VIEW_CHANGE.equals(eventType)) {
            String path = extractOptionalString(eventJson, KEY_PATH);
            String xpath = extractOptionalString(eventJson, KEY_XPATH);
            if (path == null || path.isEmpty() || xpath == null || xpath.isEmpty()) {
                Logger.w(TAG, "Dropped UniMP VIEW_CHANGE event for appId=" + appId + ": missing path or xpath.");
                return;
            }
            builder = new HybridViewElementEvent.Builder(AutotrackEventType.VIEW_CHANGE);
        } else if (TrackEventType.LOGIN_USER_ATTRIBUTES.equals(eventType)) {
            if (!allowIdentityWrite) {
                Logger.w(TAG, "Blocked UniMP LOGIN_USER_ATTRIBUTES for appId=" + appId + ": allowIdentityWrite is false.");
                return;
            }
            JSONObject attributes = eventJson.optJSONObject(KEY_ATTRIBUTES);
            if (attributes == null || attributes.length() == 0) {
                Logger.w(TAG, "Dropped UniMP LOGIN_USER_ATTRIBUTES for appId=" + appId + ": empty attributes.");
                return;
            }
            builder = new LoginUserAttributesEvent.Builder();
        } else {
            Logger.w(TAG, "Ignored unsupported UniMP eventType=" + eventType + " for appId=" + appId);
            return;
        }

        // 仅保留白名单字段，并强制使用宿主回调的可信 appId 覆写 domain，防止客体伪造
        stripDisallowedEventFields(eventJson);
        eventJson.put(KEY_DOMAIN, appId);

        // 将 JSON 字段注入 Builder 后投递至采集主线程
        EventBuilderProvider.parseFrom(builder, eventJson);
        TrackMainThread.trackMain().postEventToTrackMain(builder);
    }

    private static void handleSetNativeUserId(TrackerContext trackerContext, Object rawPayload) {
        if (!(rawPayload instanceof String)) {
            Logger.w(TAG, "Dropped setNativeUserId: payload is not a String.");
            return;
        }
        // 空 userId 直接丢弃；清除登录身份需显式发送 clearNativeUserId 指令
        final String userId = (String) rawPayload;
        if (userId.isEmpty()) {
            Logger.w(TAG, "Dropped setNativeUserId: userId is empty.");
            return;
        }
        postIdentityAction(trackerContext, new IdentityAction() {
            @Override
            public void execute(UserInfoProvider userInfoProvider) {
                userInfoProvider.setLoginUserId(userId);
            }
        });
    }

    private static void handleSetNativeUserIdAndUserKey(TrackerContext trackerContext, Object rawPayload) throws JSONException {
        JSONObject payload = toJsonObject(rawPayload, false);
        if (payload == null) {
            Logger.w(TAG, "Dropped setNativeUserIdAndUserKey: invalid or oversized payload.");
            return;
        }
        Object rawUserId = payload.opt(KEY_USER_ID);
        if (!(rawUserId instanceof String)) {
            Logger.w(TAG, "Dropped setNativeUserIdAndUserKey: userId is not a String.");
            return;
        }
        final String userId = (String) rawUserId;
        if (userId.isEmpty()) {
            Logger.w(TAG, "Dropped setNativeUserIdAndUserKey: userId is empty.");
            return;
        }

        // 缺省、null 或空串 userKey 统一归一化为 null，以便清除原有 userKey
        Object rawUserKey = payload.opt(KEY_USER_KEY);
        final String userKey;
        if (rawUserKey == null || rawUserKey == JSONObject.NULL) {
            userKey = null;
        } else if (rawUserKey instanceof String) {
            String keyStr = (String) rawUserKey;
            userKey = keyStr.isEmpty() ? null : keyStr;
        } else {
            Logger.w(TAG, "Dropped setNativeUserIdAndUserKey: userKey is not a String.");
            return;
        }

        postIdentityAction(trackerContext, new IdentityAction() {
            @Override
            public void execute(UserInfoProvider userInfoProvider) {
                userInfoProvider.setLoginUserId(userId, userKey);
            }
        });
    }

    private static void handleClearNativeUserId(TrackerContext trackerContext) {
        postIdentityAction(trackerContext, new IdentityAction() {
            @Override
            public void execute(UserInfoProvider userInfoProvider) {
                userInfoProvider.setLoginUserId(null, null);
            }
        });
    }

    private static void postIdentityAction(final TrackerContext trackerContext, final IdentityAction action) {
        if (trackerContext == null) {
            Logger.w(TAG, "UniAppLibraryGioModule is not registered; identity operation skipped.");
            return;
        }
        final UserInfoProvider userInfoProvider = trackerContext.getUserInfoProvider();
        if (userInfoProvider == null) {
            return;
        }
        // 切回采集主线程执行身份变更，并在真正执行前二次校验 SDK 初始化状态
        TrackMainThread.trackMain().postActionToTrackMain(new Runnable() {
            @Override
            public void run() {
                if (!TrackerContext.initializedSuccessfully()) {
                    return;
                }
                action.execute(userInfoProvider);
            }
        });
    }

    private static boolean isDataCollectionEnabled(TrackerContext trackerContext) {
        ConfigurationProvider configurationProvider = trackerContext.getConfigurationProvider();
        if (configurationProvider == null) {
            return false;
        }
        CoreConfiguration core = configurationProvider.core();
        return core != null && core.isDataCollectionEnabled();
    }

    /**
     * 将桥接载荷规范为 JSONObject，并限制序列化长度不超过 {@link #MAX_PAYLOAD_LENGTH}。
     */
    private static JSONObject toJsonObject(Object data, boolean copyIfJsonObject) throws JSONException {
        if (data == null || data == JSONObject.NULL) {
            return null;
        }
        if (data instanceof JSONObject) {
            if (!copyIfJsonObject) {
                return (JSONObject) data;
            }
            String serialized = data.toString();
            if (serialized.length() > MAX_PAYLOAD_LENGTH) {
                return null;
            }
            return new JSONObject(serialized);
        }
        if (data instanceof String) {
            String raw = (String) data;
            if (raw.length() > MAX_PAYLOAD_LENGTH) {
                return null;
            }
            String text = raw.trim();
            if (text.isEmpty()) {
                return null;
            }
            return new JSONObject(text);
        }
        if (data instanceof Map<?, ?>) {
            // 通过共享预算数组在递归阶段提前中止超大 Map，避免先构造巨型对象再判长
            int[] remaining = new int[]{MAX_PAYLOAD_LENGTH};
            JSONObject converted = mapToJsonObject((Map<?, ?>) data, 0, remaining);
            if (converted == null || converted.toString().length() > MAX_PAYLOAD_LENGTH) {
                return null;
            }
            return converted;
        }
        return null;
    }

    /**
     * 递归转换 Map 为 JSONObject，同时校验嵌套深度与剩余字节预算以防止循环引用或超大载荷。
     */
    private static JSONObject mapToJsonObject(Map<?, ?> map, int depth, int[] remaining) throws JSONException {
        if (depth > MAX_NESTED_DEPTH) {
            throw new JSONException("Max nesting depth exceeded");
        }
        remaining[0] -= 2;
        if (remaining[0] < 0) {
            return null;
        }
        JSONObject result = new JSONObject();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object key = entry.getKey();
            if (!(key instanceof String)) {
                continue;
            }
            String keyStr = (String) key;
            remaining[0] -= keyStr.length() + 4;
            if (remaining[0] < 0) {
                return null;
            }
            Object value = convertValue(entry.getValue(), depth + 1, remaining);
            if (remaining[0] < 0) {
                return null;
            }
            if (value != null) {
                result.put(keyStr, value);
            }
        }
        return result;
    }

    private static Object convertValue(Object value, int depth, int[] remaining) throws JSONException {
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        if (value instanceof String) {
            remaining[0] -= ((String) value).length() + 2;
            return value;
        }
        if (value instanceof JSONObject || value instanceof JSONArray) {
            remaining[0] -= value.toString().length();
            return value;
        }
        if (value instanceof Number || value instanceof Boolean) {
            remaining[0] -= value.toString().length();
            return value;
        }
        if (value instanceof Map<?, ?>) {
            return mapToJsonObject((Map<?, ?>) value, depth, remaining);
        }
        if (value instanceof Collection<?>) {
            if (depth > MAX_NESTED_DEPTH) {
                throw new JSONException("Max nesting depth exceeded");
            }
            remaining[0] -= 2;
            if (remaining[0] < 0) {
                return null;
            }
            JSONArray array = new JSONArray();
            for (Object item : (Collection<?>) value) {
                Object converted = convertValue(item, depth + 1, remaining);
                remaining[0] -= 1;
                if (remaining[0] < 0) {
                    return null;
                }
                array.put(converted);
            }
            return array;
        }
        if (value.getClass().isArray()) {
            if (depth > MAX_NESTED_DEPTH) {
                throw new JSONException("Max nesting depth exceeded");
            }
            remaining[0] -= 2;
            if (remaining[0] < 0) {
                return null;
            }
            int length = Array.getLength(value);
            JSONArray array = new JSONArray();
            for (int i = 0; i < length; i++) {
                Object converted = convertValue(Array.get(value, i), depth + 1, remaining);
                remaining[0] -= 1;
                if (remaining[0] < 0) {
                    return null;
                }
                array.put(converted);
            }
            return array;
        }
        String text = String.valueOf(value);
        remaining[0] -= text.length() + 2;
        return text;
    }

    /**
     * 移除不在 {@link #ALLOWED_EVENT_FIELDS} 白名单中的顶层事件字段。
     */
    private static void stripDisallowedEventFields(JSONObject eventJson) {
        List<String> keysToRemove = new ArrayList<>();
        Iterator<String> keys = eventJson.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!ALLOWED_EVENT_FIELDS.contains(key)) {
                keysToRemove.add(key);
            }
        }
        for (String key : keysToRemove) {
            eventJson.remove(key);
        }
    }

    /**
     * 清理事件顶层及 attributes 中的 JSON null 字段。
     */
    private static void sanitizeNullValues(JSONObject jsonObject) {
        List<String> keysToRemove = new ArrayList<>();
        Iterator<String> keys = jsonObject.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (jsonObject.isNull(key)) {
                keysToRemove.add(key);
            }
        }
        for (String key : keysToRemove) {
            jsonObject.remove(key);
        }
        JSONObject attributes = jsonObject.optJSONObject(KEY_ATTRIBUTES);
        if (attributes != null) {
            List<String> attrKeysToRemove = new ArrayList<>();
            Iterator<String> attrKeys = attributes.keys();
            while (attrKeys.hasNext()) {
                String key = attrKeys.next();
                if (attributes.isNull(key)) {
                    attrKeysToRemove.add(key);
                }
            }
            for (String key : attrKeysToRemove) {
                attributes.remove(key);
            }
        }
    }

    private static String extractOptionalString(JSONObject jsonObject, String key) {
        Object value = jsonObject.opt(key);
        if (value instanceof String) {
            return (String) value;
        }
        return null;
    }

    private interface IdentityAction {
        void execute(UserInfoProvider userInfoProvider);
    }
}
