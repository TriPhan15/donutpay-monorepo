package vn.edu.huit.finance.core.Util;

import java.time.LocalDate;

/**
 * Cận dưới chung cho mọi ngày người dùng gửi lên (giao dịch, hóa đơn, ngân sách): một ngày trước đó chỉ có thể là gõ
 * nhầm, và nó làm lệch báo cáo, thống kê theo tháng.
 */
public final class DateBounds {

    public static final int MIN_YEAR = 2000;
    public static final LocalDate EARLIEST_DATE = LocalDate.of(MIN_YEAR, 1, 1);
    /** {@link #EARLIEST_DATE} như người dùng đọc, dùng trong thông báo lỗi (cả trong annotation nên phải là hằng chuỗi). */
    public static final String EARLIEST_DATE_TEXT = "01/01/2000";

    private DateBounds() {
    }

    /** True khi [date] có giá trị và trước {@link #EARLIEST_DATE}; null nghĩa là "không gửi" nên không bị chặn. */
    public static boolean isBeforeEarliest(LocalDate date) {
        return date != null && date.isBefore(EARLIEST_DATE);
    }
}
