import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Booking service for the live Team A HTTP booking flow.
 *
 * All decisions for a resource are serialized by locking its resources row.
 * The in-memory LockManager remains part of the separate OS simulation.
 */
public class BookingService {

    private static final int MAX_BOOKING_ATTEMPTS = 3;

    public static class Result {
        public int bookingId = -1;
        public String status;
        public String message;
        public int waitlistPosition;
        public int priority;
        public int queueSize;
        public boolean ok = true;
    }

    public static Result createOrWaitlist(
            int userId,
            String labId,
            String date,
            String startTime,
            String endTime,
            String purpose,
            int priority
    ) {
        Result rejected = new Result();
        rejected.priority = priority;

        final int resourceId;
        final int slotId;
        try {
            resourceId = Db.findResourceIdByNode(labId);
            if (resourceId < 0) {
                return rejected(rejected, "Unknown labId: " + labId);
            }

            slotId = Db.findSlotId(startTime, endTime);
            if (slotId < 0) {
                return rejected(rejected,
                        "No matching time slot for " + startTime + " - " + endTime);
            }
        } catch (SQLException e) {
            return rejected(rejected, "DB error: " + e.getMessage());
        }

        for (int attempt = 1; attempt <= MAX_BOOKING_ATTEMPTS; attempt++) {
            try {
                return createBookingAttempt(
                        userId, labId, date, purpose, priority,
                        resourceId, slotId);
            } catch (SQLException e) {
                if (!isRetryableConcurrencyError(e) || attempt == MAX_BOOKING_ATTEMPTS) {
                    String message = isRetryableConcurrencyError(e)
                            ? "Database is busy; please retry your booking."
                            : "DB error: " + e.getMessage();
                    return rejected(rejected, message);
                }

                // Retry the complete transaction, never just the failed statement.
                try {
                    Thread.sleep(75L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return rejected(rejected,
                            "Booking retry was interrupted; please try again.");
                }
            }
        }

        return rejected(rejected, "Unable to process booking; please try again.");
    }

    private static Result createBookingAttempt(
            int userId,
            String labId,
            String date,
            String purpose,
            int priority,
            int resourceId,
            int slotId
    ) throws SQLException {
        Result result = new Result();
        result.priority = priority;

        try (Connection conn = Db.get()) {
            conn.setAutoCommit(false);

            try {
                // Mutual exclusion: serialize all booking decisions for this resource.
                String lockSql =
                        "SELECT ResourceId FROM resources WHERE ResourceId = ? FOR UPDATE";
                try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
                    ps.setInt(1, resourceId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("Resource no longer exists: " + resourceId);
                        }
                    }
                }

                // This check must be after the lock and on this transaction's connection.
                // Otherwise two simultaneous requests from the same user can both pass it.
                if (userHasActiveBooking(conn, userId, resourceId, slotId, date)) {
                    conn.rollback();
                    return rejected(result,
                            "You already have a request for this resource and slot");
                }

                int identityId = getActiveIdentityId(conn, userId);
                if (identityId < 1) {
                    conn.rollback();
                    return rejected(result,
                            "Active user identity was not found; booking was not created.");
                }

                int confirmed = 0;
                String countSql =
                        "SELECT COUNT(*) FROM bookings " +
                        "WHERE ResourceId=? AND SlotId=? AND BookingDate=? " +
                        "AND Status IN ('Pending','Confirmed')";
                try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                    ps.setInt(1, resourceId);
                    ps.setInt(2, slotId);
                    ps.setString(3, date);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            confirmed = rs.getInt(1);
                        }
                    }
                }

                String status = confirmed == 0 ? "Confirmed" : "Waitlisted";
                int bookingId;
                String insertSql =
                        "INSERT INTO bookings " +
                        "(UserId, IdentityId, ResourceId, SlotId, BookingDate, Purpose, Status, Priority) " +
                        "VALUES (?,?,?,?,?,?,?,?)";
                try (PreparedStatement ps = conn.prepareStatement(
                        insertSql, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setInt(1, userId);
                    ps.setInt(2, identityId);
                    ps.setInt(3, resourceId);
                    ps.setInt(4, slotId);
                    ps.setString(5, date);
                    ps.setString(6, purpose);
                    ps.setString(7, status);
                    ps.setInt(8, priority);
                    ps.executeUpdate();

                    try (ResultSet rs = ps.getGeneratedKeys()) {
                        if (!rs.next()) {
                            throw new SQLException("Booking insert did not return a BookingId");
                        }
                        bookingId = rs.getInt(1);
                    }
                }

                int position = 0;
                if ("Waitlisted".equals(status)) {
                    // Preserve priority ordering, with BookingId as FIFO tie-breaker.
                    String positionSql =
                            "SELECT COUNT(*) FROM bookings " +
                            "WHERE ResourceId=? AND SlotId=? AND BookingDate=? " +
                            "AND Status='Waitlisted' " +
                            "AND (Priority < ? OR (Priority = ? AND BookingId < ?))";
                    try (PreparedStatement ps = conn.prepareStatement(positionSql)) {
                        ps.setInt(1, resourceId);
                        ps.setInt(2, slotId);
                        ps.setString(3, date);
                        ps.setInt(4, priority);
                        ps.setInt(5, priority);
                        ps.setInt(6, bookingId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                position = rs.getInt(1) + 1;
                            }
                        }
                    }

                    // Re-number the entire queue so a newly arrived higher-priority
                    // request also moves existing lower-priority entries down.
                    recalculateWaitlistPositions(conn, resourceId, slotId, date);
                }

                conn.commit();

                result.bookingId = bookingId;
                result.status = status;
                if ("Confirmed".equals(status)) {
                    result.message = "Booking confirmed";
                } else {
                    result.waitlistPosition = position;
                    result.message = "Resource is occupied. You are waitlist #" + position;
                }
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }

        // These are post-commit side effects. A notification/audit outage must not
        // tell the client that an already-committed booking was rejected.
        if ("Confirmed".equals(result.status)) {
            safeAudit(userId, "CREATE_BOOKING", result.bookingId,
                    "Confirmed priority=" + priority);
            safeNotification(userId, result.bookingId,
                    "Your booking for " + labId + " on " + date + " is confirmed.");
        } else if ("Waitlisted".equals(result.status)) {
            safeAudit(userId, "WAITLIST_BOOKING", result.bookingId,
                    "position=" + result.waitlistPosition + " priority=" + priority);
        }

        return result;
    }

    private static void recalculateWaitlistPositions(
            Connection conn, int resourceId, int slotId, String date
    ) throws SQLException {
        List<Integer> bookingIds = new ArrayList<>();
        String selectSql =
                "SELECT BookingId FROM bookings " +
                "WHERE ResourceId = ? AND SlotId = ? AND BookingDate = ? " +
                "AND Status = 'Waitlisted' ORDER BY Priority ASC, BookingId ASC";
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setInt(1, resourceId);
            ps.setInt(2, slotId);
            ps.setString(3, date);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    bookingIds.add(rs.getInt("BookingId"));
                }
            }
        }

        String updateSql = "UPDATE bookings SET WaitlistPosition = ? WHERE BookingId = ?";
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            for (int i = 0; i < bookingIds.size(); i++) {
                ps.setInt(1, i + 1);
                ps.setInt(2, bookingIds.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static int getActiveIdentityId(Connection conn, int userId) throws SQLException {
        String sql = "SELECT IdentityId FROM users WHERE UserId = ? AND Status = 'Active'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    int identityId = rs.getInt("IdentityId");
                    return rs.wasNull() ? -1 : identityId;
                }
            }
        }
        return -1;
    }

    private static boolean userHasActiveBooking(
            Connection conn, int userId, int resourceId, int slotId, String date
    ) throws SQLException {
        String sql =
                "SELECT COUNT(*) FROM bookings " +
                "WHERE UserId=? AND ResourceId=? AND SlotId=? AND BookingDate=? " +
                "AND Status IN ('Pending','Confirmed','Waitlisted')";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            ps.setInt(2, resourceId);
            ps.setInt(3, slotId);
            ps.setString(4, date);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static boolean isRetryableConcurrencyError(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            if (current.getErrorCode() == 1213 || current.getErrorCode() == 1205
                    || "40001".equals(current.getSQLState())) {
                return true;
            }
            Throwable cause = current.getCause();
            while (cause != null) {
                if (cause instanceof SQLException) {
                    SQLException sqlCause = (SQLException) cause;
                    if (sqlCause.getErrorCode() == 1213 || sqlCause.getErrorCode() == 1205
                            || "40001".equals(sqlCause.getSQLState())) {
                        return true;
                    }
                }
                cause = cause.getCause();
            }
        }
        return false;
    }

    private static void safeAudit(
            int userId, String action, int bookingId, String detail
    ) {
        try {
            Db.insertAudit(userId, action, "BOOKING", bookingId, detail);
        } catch (SQLException e) {
            System.err.println("Booking committed, but audit insert failed: " + e.getMessage());
        }
    }

    private static void safeNotification(int userId, int bookingId, String message) {
        try {
            Db.insertNotification(userId, bookingId, message);
        } catch (SQLException e) {
            System.err.println("Booking committed, but notification insert failed: " + e.getMessage());
        }
    }

    private static Result rejected(Result result, String message) {
        result.ok = false;
        result.status = "Rejected";
        result.message = message;
        return result;
    }

    // ----------------------------------------------------------------
    // promoteAfterCancel
    // ----------------------------------------------------------------
    public static Map<String, Object> promoteAfterCancel(
            String labId, String date, String startTime, String endTime
    ) {
        Map<String, Object> out = new HashMap<>();
        out.put("promoted", false);

        final int resourceId;
        final int slotId;
        try {
            resourceId = Db.findResourceIdByNode(labId);
            if (resourceId < 0) {
                out.put("message", "Unknown labId: " + labId);
                return out;
            }
            slotId = Db.findSlotId(startTime, endTime);
            if (slotId < 0) {
                out.put("message", "No matching slot");
                return out;
            }
        } catch (SQLException e) {
            out.put("message", "DB error: " + e.getMessage());
            return out;
        }

        for (int attempt = 1; attempt <= MAX_BOOKING_ATTEMPTS; attempt++) {
            try {
                Promotion promotion = promoteNextWaiterAttempt(resourceId, slotId, date);
                if (promotion.bookingId < 0) {
                    out.put("message", promotion.message);
                    return out;
                }

                // The promotion is committed. Notification/audit failures must not
                // reverse the successful response or invite a duplicate promotion.
                safeNotification(promotion.userId, promotion.bookingId,
                        "Good news! Your waitlisted booking #" + promotion.bookingId
                                + " is now confirmed.");
                safeAudit(promotion.userId, "PROMOTE_WAITLIST",
                        promotion.bookingId, "Confirmed");

                out.put("promoted", true);
                out.put("bookingId", promotion.bookingId);
                out.put("winnerUserId", promotion.userId);
                out.put("message", "Promoted booking #" + promotion.bookingId);
                return out;
            } catch (SQLException e) {
                if (!isRetryableConcurrencyError(e) || attempt == MAX_BOOKING_ATTEMPTS) {
                    out.put("message", isRetryableConcurrencyError(e)
                            ? "Database is busy; promotion can be retried."
                            : "DB error: " + e.getMessage());
                    return out;
                }
                try {
                    Thread.sleep(75L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    out.put("message", "Promotion retry was interrupted.");
                    return out;
                }
            }
        }

        out.put("message", "Unable to promote waitlist entry; please retry.");
        return out;
    }

    private static Promotion promoteNextWaiterAttempt(
            int resourceId, int slotId, String date
    ) throws SQLException {
        try (Connection conn = Db.get()) {
            conn.setAutoCommit(false);
            try {
                // Use the same lock order as booking creation: resource row first.
                String resourceLock =
                        "SELECT ResourceId FROM resources WHERE ResourceId = ? FOR UPDATE";
                try (PreparedStatement ps = conn.prepareStatement(resourceLock)) {
                    ps.setInt(1, resourceId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("Resource no longer exists: " + resourceId);
                        }
                    }
                }

                // A new booking may have arrived after cancellation committed but
                // before this promotion request acquired the resource lock. Never
                // promote a waiter if that slot has already been filled again.
                String occupiedSql =
                        "SELECT COUNT(*) FROM bookings " +
                        "WHERE ResourceId = ? AND SlotId = ? AND BookingDate = ? " +
                        "AND Status IN ('Pending', 'Confirmed')";
                try (PreparedStatement ps = conn.prepareStatement(occupiedSql)) {
                    ps.setInt(1, resourceId);
                    ps.setInt(2, slotId);
                    ps.setString(3, date);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getInt(1) > 0) {
                            conn.commit();
                            return new Promotion(-1, -1,
                                    "Slot is already occupied; no waitlist promotion needed.");
                        }
                    }
                }

                int bookingId = -1;
                int userId = -1;
                String waiterSql =
                        "SELECT BookingId, UserId FROM bookings " +
                        "WHERE ResourceId = ? AND SlotId = ? AND BookingDate = ? " +
                        "AND Status = 'Waitlisted' " +
                        "ORDER BY Priority ASC, BookingId ASC LIMIT 1 FOR UPDATE";
                try (PreparedStatement ps = conn.prepareStatement(waiterSql)) {
                    ps.setInt(1, resourceId);
                    ps.setInt(2, slotId);
                    ps.setString(3, date);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            bookingId = rs.getInt("BookingId");
                            userId = rs.getInt("UserId");
                        }
                    }
                }

                if (bookingId < 0) {
                    conn.commit();
                    return new Promotion(-1, -1, "No waitlist entries");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE bookings SET Status = 'Confirmed', WaitlistPosition = NULL " +
                        "WHERE BookingId = ? AND Status = 'Waitlisted'")) {
                    ps.setInt(1, bookingId);
                    if (ps.executeUpdate() != 1) {
                        throw new SQLException("Waitlist entry changed before promotion");
                    }
                }

                recalculateWaitlistPositions(conn, resourceId, slotId, date);
                conn.commit();
                return new Promotion(bookingId, userId, "Promoted booking #" + bookingId);
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    private static final class Promotion {
        final int bookingId;
        final int userId;
        final String message;

        Promotion(int bookingId, int userId, String message) {
            this.bookingId = bookingId;
            this.userId = userId;
            this.message = message;
        }
    }
}
