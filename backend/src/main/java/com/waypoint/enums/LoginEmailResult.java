package com.waypoint.enums;

/** What happened when a new account's sign-in details were last emailed. SENT means accepted for sending, not delivered. */
public enum LoginEmailResult {
    SENT,
    FAILED,
    /** The mail server never confirmed, so the email may or may not have gone out. */
    UNCONFIRMED
}
