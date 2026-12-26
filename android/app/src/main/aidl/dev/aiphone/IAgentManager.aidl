package dev.aiphone;

// Runtime -> manager. Never transmit media or provider data over Binder.
oneway interface IAgentManager {
    void perceive(long session, long request, String command);
    void ready(long session);
    void ended(long session, int reason);
}
