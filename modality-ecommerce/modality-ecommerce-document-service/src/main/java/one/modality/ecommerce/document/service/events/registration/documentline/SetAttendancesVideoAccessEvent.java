package one.modality.ecommerce.document.service.events.registration.documentline;

import one.modality.base.shared.entities.Attendance;
import one.modality.ecommerce.document.service.events.AbstractAttendancesEvent;

/**
 * Gives or takes away video access on days already booked (the back office's option editor). Until now the flag could
 * only be set when a day was added ({@code AddAttendancesEvent}), so changing it meant removing the day and adding it
 * again — impossible once a day was watched, since a media consumption points at its attendance.
 *
 * <p>It changes that flag and nothing else. In particular, on submit it never writes the attendance's line nor the
 * line's booking, unlike its parents: the ids come from the client, and an attendance named beside another line must
 * not be moved to it. No date, presence or charge changes either, so the booking is not repriced.
 *
 * <p>A back-office event: it is not in {@code DocumentSubmitAuthorization.FRONT_OFFICE_EVENTS}, so a member cannot
 * give themselves video access with it. {@code BackofficeSubmitScope} judges each attendance by its own booking.
 *
 * @author Claude Code
 */
public final class SetAttendancesVideoAccessEvent extends AbstractAttendancesEvent {

    private final boolean videoAccessEnabled;

    public SetAttendancesVideoAccessEvent(Object documentPrimaryKey, Object documentLinePrimaryKey, Object[] attendancesPrimaryKeys, boolean videoAccessEnabled) {
        super(documentPrimaryKey, documentLinePrimaryKey, attendancesPrimaryKeys, null, null);
        this.videoAccessEnabled = videoAccessEnabled;
    }

    public boolean isVideoAccessEnabled() {
        return videoAccessEnabled;
    }

    @Override
    public void replayEventOnDocumentLine() {
        if (isForSubmit())
            playedOnDocumentLine = true; // the line is named, not changed (see the class comment)
        else
            super.replayEventOnDocumentLine();
    }

    @Override
    protected void replayEventOnAttendances() {
        Object[] attendancesPrimaryKeys = getAttendancesPrimaryKeys();
        for (int i = 0; i < attendancesPrimaryKeys.length; i++) {
            Attendance attendance = createAttendance(attendancesPrimaryKeys[i]);
            attendance.setVideoAccessEnabled(videoAccessEnabled);
            attendances[i] = attendance;
        }
        playedOnAttendances = true;
    }
}
