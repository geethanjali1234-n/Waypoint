package com.waypoint.dto.myhr;

import com.waypoint.entity.User;

import java.time.LocalDateTime;

/** The latest sign-in details email for an HR or Employee account, as shown to the people who manage it. */
public record LoginEmailStatus(State state, LocalDateTime sentAt, String recipientEmail, String failureReason) {

    public enum State { SIGNED_IN, SENT, FAILED, UNCONFIRMED, NOT_TRACKED }

    public static LoginEmailStatus of(User user) {
        // Replacing the temporary password is the proof that the sign-in details arrived, whatever the send reported.
        State state = !Boolean.TRUE.equals(user.getMustChangePassword()) ? State.SIGNED_IN
                : user.getLoginEmailResult() == null ? State.NOT_TRACKED
                : State.valueOf(user.getLoginEmailResult().name());
        return new LoginEmailStatus(state, user.getLoginEmailAt(), user.getLoginEmailRecipient(),
                state == State.FAILED ? user.getLoginEmailFailure() : null);
    }
}
