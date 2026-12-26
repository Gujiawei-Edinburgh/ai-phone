package dev.aiphone;
import dev.aiphone.IAgentManager;

oneway interface IAgentRuntime {
    void start(long session, boolean video, boolean offline, IAgentManager manager);
    void stop(long session);
}
