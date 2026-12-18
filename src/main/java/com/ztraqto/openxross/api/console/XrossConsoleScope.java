package com.ztraqto.openxross.api.console;

public enum XrossConsoleScope {
    LIFECYCLE_ONLY,
    WARNINGS_AND_LIFECYCLE,
    ALL,

    /** Stored-setting compatibility with OpenXross &lt;= 1.5.x. */
    @Deprecated(since = "1.6.0", forRemoval = true)
    APPROVALS_ONLY,
    /** Stored-setting compatibility with OpenXross &lt;= 1.5.x. */
    @Deprecated(since = "1.6.0", forRemoval = true)
    WARNINGS_AND_APPROVALS;

    public XrossConsoleScope normalized() {
        return switch (this) {
            case APPROVALS_ONLY -> LIFECYCLE_ONLY;
            case WARNINGS_AND_APPROVALS -> WARNINGS_AND_LIFECYCLE;
            default -> this;
        };
    }
}
