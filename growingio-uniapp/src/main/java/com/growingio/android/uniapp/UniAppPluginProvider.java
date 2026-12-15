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

import com.growingio.android.sdk.TrackerContext;
import com.growingio.android.sdk.track.providers.TrackerLifecycleProvider;

/**
 * 随 SDK 生命周期持有当前活跃的 {@link TrackerContext}，供 {@link GrowingUniAppPlugin} 访问配置与用户身份。
 */
class UniAppPluginProvider implements TrackerLifecycleProvider {

    private static class SingleInstance {
        private static final UniAppPluginProvider INSTANCE = new UniAppPluginProvider();
    }

    static UniAppPluginProvider get() {
        return SingleInstance.INSTANCE;
    }

    private volatile TrackerContext trackerContext;

    private UniAppPluginProvider() {
    }

    @Override
    public void setup(TrackerContext context) {
        this.trackerContext = context;
    }

    void attachContext(TrackerContext context) {
        if (context != null) {
            this.trackerContext = context;
        }
    }

    @Override
    public void shutdown() {
        this.trackerContext = null;
    }

    TrackerContext getTrackerContext() {
        return trackerContext;
    }
}
