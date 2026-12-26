package dev.aiphone;
import android.view.Surface;
import dev.aiphone.IAgentManager;

oneway interface IAgentRuntime {
    void start(long session, boolean video, boolean offline, String scope, IAgentManager manager);
    void perceived(long session, long request, String payload);
    void camera(long session, boolean enabled, boolean front);
    void preview(long session, in @nullable Surface surface);
    void stop(long session);
}
