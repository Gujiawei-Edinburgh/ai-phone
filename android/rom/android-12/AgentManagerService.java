package com.android.server;

import android.content.Context;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

/** Local-only gesture probe for debuggable builds. No application or capture is started. */
public final class AgentManagerService extends SystemService {
    private static final String TAG = "AgentManagerService";
    private static final String DOUBLE_PRESS = "ai_phone_double_press_power";

    public AgentManagerService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        publishLocalService(AgentManagerService.class, this);
        Slog.i(TAG, "Power gesture service ready");
    }

    /** Called on the input path, after the double-tap and user setup checks. */
    boolean onPowerDoublePress() {
        if (Settings.Secure.getIntForUser(getContext().getContentResolver(),
                DOUBLE_PRESS, 0, UserHandle.USER_CURRENT) != 1) {
            return false;
        }
        Slog.i(TAG, "Agent invocation requested");
        return true;
    }
}
