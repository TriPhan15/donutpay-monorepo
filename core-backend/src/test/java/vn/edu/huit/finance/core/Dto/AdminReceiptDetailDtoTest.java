package vn.edu.huit.finance.core.Dto;

import org.junit.jupiter.api.Test;
import vn.edu.huit.finance.core.Entity.Receipt;
import vn.edu.huit.finance.core.Entity.Transaction;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminReceiptDetailDtoTest {

    private static final LocalDateTime BOUGHT_AT = LocalDateTime.of(2026, 11, 28, 9, 15);

    private static Receipt receiptSavedAs(String note, String location, LocalDateTime date, String amount) {
        Transaction transaction = new Transaction();
        transaction.setNote(note);
        transaction.setLocation(location);
        transaction.setTransactionDate(date);
        transaction.setAmount(new BigDecimal(amount));
        Receipt receipt = new Receipt();
        receipt.setTransaction(transaction);
        return receipt;
    }

    private static ExtractedReceiptDto ai(String seller, String address, LocalDateTime timestamp, String total) {
        return ExtractedReceiptDto.builder().seller(seller).address(address).timestamp(timestamp)
                .totalCost(total == null ? null : new BigDecimal(total)).build();
    }

    @Test
    void sameValuesAfterTrimScaleAndSeconds_nothingDiffers() {
        AdminReceiptDetailDto detail = AdminReceiptDetailDto.of(
                receiptSavedAs(" Highlands ", "12 Nguyễn Trãi", BOUGHT_AT.plusSeconds(40), "120000.00"),
                ai("Highlands", "12 Nguyễn Trãi ", BOUGHT_AT, "120000"));

        assertFalse(detail.isSellerDiffers());
        assertFalse(detail.isAddressDiffers());
        assertFalse(detail.isDateDiffers());
        assertFalse(detail.isTotalDiffers());
    }

    @Test
    void everyFieldTheUserChanged_differs() {
        AdminReceiptDetailDto detail = AdminReceiptDetailDto.of(
                receiptSavedAs("Highlands Coffee", "15 Lê Lợi", BOUGHT_AT.plusHours(1), "125000"),
                ai("highlands", "12 Nguyễn Trãi", BOUGHT_AT, "120000"));

        assertTrue(detail.isSellerDiffers());
        assertTrue(detail.isAddressDiffers());
        assertTrue(detail.isDateDiffers());
        assertTrue(detail.isTotalDiffers());
    }

    @Test
    void aFieldTheAiDidNotRead_differsFromASavedValue() {
        AdminReceiptDetailDto detail = AdminReceiptDetailDto.of(
                receiptSavedAs("Highlands", "12 Nguyễn Trãi", BOUGHT_AT, "120000"), ExtractedReceiptDto.empty());

        assertTrue(detail.isSellerDiffers());
        assertTrue(detail.isTotalDiffers());
        assertTrue(detail.isDateDiffers());
    }

    @Test
    void fillerLocation_titleOrDefault_isNoAddressSoItDoesNotDiffer() {
        AdminReceiptDetailDto title = AdminReceiptDetailDto.of(
                receiptSavedAs("Circle K", "Circle K", BOUGHT_AT, "50000"), ai("Circle K", null, BOUGHT_AT, "50000"));
        AdminReceiptDetailDto defaultLocation = AdminReceiptDetailDto.of(
                receiptSavedAs("Circle K", Transaction.DEFAULT_LOCATION, BOUGHT_AT, "50000"),
                ai("Circle K", null, BOUGHT_AT, "50000"));

        assertFalse(title.isAddressDiffers());
        assertFalse(defaultLocation.isAddressDiffers());
    }

    @Test
    void aReceiptWithoutTransaction_hasNoSavedSideNorRating() {
        AdminReceiptDetailDto detail = AdminReceiptDetailDto.of(new Receipt(), ai(null, null, null, null));

        assertNull(detail.getSavedTitle());
        assertNull(detail.getRating());
        assertFalse(detail.isSellerDiffers());
        assertFalse(detail.isTotalDiffers());
    }
}
