package vn.edu.huit.finance.core.Dto;

import lombok.Builder;
import lombok.Value;
import vn.edu.huit.finance.core.Entity.Receipt;
import vn.edu.huit.finance.core.Entity.Transaction;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Chi tiết một hóa đơn cho quản trị: bốn trường AI đọc (lần đọc mới nhất) đặt cạnh bốn trường người dùng đã lưu trong
 * giao dịch, cờ "khác nhau" cho từng trường, và đánh giá sao + ghi chú của giao dịch.
 */
@Value
@Builder
public class AdminReceiptDetailDto {
    String aiSeller;
    String aiAddress;
    LocalDateTime aiDateTime;
    BigDecimal aiTotal;

    String savedTitle;
    String savedLocation;
    LocalDateTime savedDateTime;
    BigDecimal savedAmount;

    BigDecimal rating;
    String reviewNote;

    boolean sellerDiffers;
    boolean addressDiffers;
    boolean dateDiffers;
    boolean totalDiffers;

    /** Ghép lần đọc của AI với giao dịch mang hóa đơn; hóa đơn chưa gắn giao dịch thì bên "người dùng lưu" để trống. */
    public static AdminReceiptDetailDto of(Receipt receipt, ExtractedReceiptDto ai) {
        Transaction saved = receipt.getTransaction();
        String title = saved == null ? null : saved.getNote();
        String location = saved == null ? null : saved.confirmedAddress();
        LocalDateTime date = saved == null ? null : saved.getTransactionDate();
        BigDecimal amount = saved == null ? null : saved.getAmount();
        return AdminReceiptDetailDto.builder()
                .aiSeller(ai.getSeller()).aiAddress(ai.getAddress()).aiDateTime(ai.getTimestamp()).aiTotal(ai.getTotalCost())
                .savedTitle(title).savedLocation(location).savedDateTime(date).savedAmount(amount)
                .rating(saved == null ? null : saved.getRating())
                .reviewNote(saved == null ? null : saved.getReviewNote())
                .sellerDiffers(textDiffers(ai.getSeller(), title))
                .addressDiffers(textDiffers(ai.getAddress(), location))
                .dateDiffers(!Objects.equals(toMinute(ai.getTimestamp()), toMinute(date)))
                .totalDiffers(amountDiffers(ai.getTotalCost(), amount))
                .build();
    }

    /** So như OcrCorrectionDetector: cắt khoảng trắng, phân biệt hoa thường; chuỗi trống coi như không có. */
    private static boolean textDiffers(String ai, String saved) {
        return !Objects.equals(trimmedOrNull(ai), trimmedOrNull(saved));
    }

    private static String trimmedOrNull(String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }

    /** 120000 và 120000.00 là một số tiền. */
    private static boolean amountDiffers(BigDecimal ai, BigDecimal saved) {
        if (ai == null || saved == null) {
            return ai != saved;
        }
        return ai.compareTo(saved) != 0;
    }

    /** Ngày giờ so tới phút (hóa đơn không in giây). */
    private static LocalDateTime toMinute(LocalDateTime dateTime) {
        return dateTime == null ? null : dateTime.truncatedTo(ChronoUnit.MINUTES);
    }
}
