package com.ztraqto.openxross.launcher;

interface SupervisorRecovery extends AutoCloseable {
    boolean start();
    void setHalted(boolean halted);
    default void notice(String message) { }
    @Override void close();
}
