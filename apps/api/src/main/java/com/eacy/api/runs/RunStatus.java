package com.eacy.api.runs;

public enum RunStatus {
    QUEUED, RUNNING, WAITING_USER, WAITING_JOB, SUCCEEDED, FAILED, CANCELLED;

    boolean allows(RunStatus target) {
        return switch (this) {
            case QUEUED -> target == RUNNING || target == CANCELLED;
            case RUNNING -> target == WAITING_USER || target == WAITING_JOB
                    || target == SUCCEEDED || target == FAILED || target == CANCELLED;
            case WAITING_USER, WAITING_JOB -> target == RUNNING || target == CANCELLED || target == FAILED;
            case SUCCEEDED, FAILED, CANCELLED -> false;
        };
    }
}
