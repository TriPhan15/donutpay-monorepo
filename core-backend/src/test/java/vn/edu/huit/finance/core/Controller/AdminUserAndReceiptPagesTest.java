package vn.edu.huit.finance.core.Controller;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.huit.finance.core.Dto.AdminReceiptDetailDto;
import vn.edu.huit.finance.core.Dto.ExtractedReceiptDto;
import vn.edu.huit.finance.core.Dto.StoreRatingDto;
import vn.edu.huit.finance.core.Entity.Receipt;
import vn.edu.huit.finance.core.Entity.Transaction;
import vn.edu.huit.finance.core.Entity.User;
import vn.edu.huit.finance.core.Repository.AppReviewRepository;
import vn.edu.huit.finance.core.Repository.CampaignRepository;
import vn.edu.huit.finance.core.Repository.CategoryRepository;
import vn.edu.huit.finance.core.Repository.ReceiptRepository;
import vn.edu.huit.finance.core.Repository.SubscriptionPlanRepository;
import vn.edu.huit.finance.core.Repository.UserRepository;
import vn.edu.huit.finance.core.Service.AdminStatisticsService;
import vn.edu.huit.finance.core.Service.AppReviewService;
import vn.edu.huit.finance.core.Service.AuditLogQueryService;
import vn.edu.huit.finance.core.Service.BackupService;
import vn.edu.huit.finance.core.Service.CustomerSegmentationService;
import vn.edu.huit.finance.core.Service.Cache.SpendingLeaderboardService;
import vn.edu.huit.finance.core.Service.CategoryService;
import vn.edu.huit.finance.core.Service.LoginAttemptService;
import vn.edu.huit.finance.core.Service.ReceiptProcessingService;
import vn.edu.huit.finance.core.Service.SubscriptionPlanService;
import vn.edu.huit.finance.core.Service.TransactionService;
import vn.edu.huit.finance.core.Service.UserService;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

/**
 * Trang quản lý người dùng và trang hóa đơn AI, render bằng Thymeleaf thật: quản lý tài khoản (thêm/sửa/khóa/xóa) nằm
 * ở /admin/users và gọi đúng các endpoint /admin/ajax/users/**; trang hóa đơn có nút Duyệt / Từ chối theo trạng thái.
 * Bỏ qua security (addFilters = false), giống AdminDashboardPageTest.
 */
@WebMvcTest(AdminController.class)
@ContextConfiguration(classes = AdminController.class)
@AutoConfigureMockMvc(addFilters = false)
class AdminUserAndReceiptPagesTest {

    @Autowired private MockMvc mockMvc;

    @MockBean private AdminStatisticsService adminStatisticsService;
    @MockBean private SpendingLeaderboardService leaderboardService;
    @MockBean private ReceiptProcessingService receiptProcessingService;
    @MockBean private UserRepository userRepo;
    @MockBean private CategoryRepository categoryRepo;
    @MockBean private CampaignRepository campaignRepo;
    @MockBean private ReceiptRepository receiptRepo;
    @MockBean private BackupService backupService;
    @MockBean private CustomerSegmentationService customerSegmentationService;
    @MockBean private UserService userService;
    @MockBean private TransactionService transactionService;
    @MockBean private EntityManager entityManager;
    @MockBean private SubscriptionPlanRepository subscriptionPlanRepository;
    @MockBean private SubscriptionPlanService subscriptionPlanService;
    @MockBean private CategoryService categoryService;
    @MockBean private AppReviewService appReviewService;
    @MockBean private AuditLogQueryService auditLogQueryService;
    @MockBean private LoginAttemptService loginAttemptService;
    @MockBean private AppReviewRepository appReviewRepository;

    private static Receipt receipt(long id, String status) {
        Receipt receipt = new Receipt();
        receipt.setId(id);
        receipt.setStatus(status);
        receipt.setVendorName("Cửa hàng " + id);
        receipt.setExtractedTotal(new BigDecimal("120000"));
        return receipt;
    }

    @Test
    void theUsersPageHoldsTheAccountManagement_andLocksThroughTheRealAjaxEndpoint() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setUsername("binh_user");
        user.setEmail("binh@example.com");
        user.setRole("ROLE_USER");
        user.setActive(true);
        when(userService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(user)));

        mockMvc.perform(get("/admin/users"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/users"))
                .andExpect(content().string(allOf(
                        containsString("binh_user"),
                        containsString("id=\"addUserModal\""),
                        containsString("id=\"editUserModal\""),
                        containsString("fetch(`/admin/ajax/users/${userId}/toggle-status`, { method: 'PUT' })"),
                        containsString("fetch(`/admin/ajax/users/${userId}`, { method: 'DELETE' })"),
                        not(containsString("/api/admin/users/")))));

        verify(receiptProcessingService, never()).listNewestFirst(any());
    }

    @Test
    void theReceiptsPageOffersApproveAndRejectOnlyWhereTheLifecycleAllowsThem() throws Exception {
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                receipt(7L, "COMPLETED_RAW"),
                receipt(8L, "CANCELED"),
                receipt(9L, "FAILED"),
                receipt(10L, "APPROVED"))));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/receipts"))
                .andExpect(content().string(allOf(
                        // Đọc xong: duyệt hoặc từ chối được.
                        containsString("action=\"/admin/receipts/approve/7\""),
                        containsString("action=\"/admin/receipts/reject/7\""),
                        // Đã hủy: không còn thao tác nào.
                        not(containsString("/admin/receipts/approve/8\"")),
                        not(containsString("/admin/receipts/reject/8\"")),
                        // Lỗi: duyệt được (số tiền của chủ hóa đơn), từ chối lần nữa thì không.
                        containsString("action=\"/admin/receipts/approve/9\""),
                        not(containsString("/admin/receipts/reject/9\"")),
                        // Đã duyệt: chỉ còn từ chối.
                        not(containsString("/admin/receipts/approve/10\"")),
                        containsString("action=\"/admin/receipts/reject/10\""),
                        // Quản lý tài khoản không còn nằm ở trang hóa đơn.
                        not(containsString("addUserModal")),
                        not(containsString("toggleUserStatus")))));

        verify(userService, never()).listNewestFirst(any(Pageable.class));
    }

    @Test
    void anApprovedReceiptIsLabelledApproved_notSuccess() throws Exception {
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                receipt(10L, "APPROVED"))));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("Đã duyệt"),
                        not(containsString("Thành công")))));
    }

    @Test
    void aReadReceiptNotYetApprovedIsStillLabelledSuccess() throws Exception {
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                receipt(7L, "COMPLETED_RAW"))));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("Thành công"),
                        not(containsString("Đã duyệt")))));
    }

    @Test
    void theAccessDeniedPageOffersLogoutAndTheAdminLogin() throws Exception {
        mockMvc.perform(get("/admin/access-denied"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/access-denied"))
                .andExpect(content().string(allOf(
                        containsString("Không có quyền truy cập"),
                        containsString("action=\"/admin/logout\""),
                        containsString("href=\"/admin/login\""))));
    }

    // ------------------------------------------------------------------------------------- ratings and receipt detail

    private static Receipt ratedReceipt(long id, String rating, String reviewNote) {
        Receipt receipt = receipt(id, "COMPLETED_RAW");
        Transaction transaction = new Transaction();
        transaction.setNote("Highlands Coffee");
        transaction.setLocation("12 Nguyễn Trãi");
        transaction.setTransactionDate(LocalDateTime.of(2026, 11, 28, 9, 15));
        transaction.setAmount(new BigDecimal("120000"));
        transaction.setRating(rating == null ? null : new BigDecimal(rating));
        transaction.setReviewNote(reviewNote);
        receipt.setTransaction(transaction);
        return receipt;
    }

    @Test
    void theReceiptsPageShowsTheRatingAndTheEscapedReviewNote_orADashWithoutOne() throws Exception {
        String longNote = "Phục vụ nhanh <b>ngon</b>, nhân viên thân thiện và quán sạch sẽ thoáng mát";
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                ratedReceipt(7L, "4.5", longNote), ratedReceipt(8L, null, null))));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("<th style=\"width: 15%;\">Đánh giá</th>"),
                        containsString("★★★★</span>"),
                        containsString("4,5/5"),
                        // Cắt ngắn trong ô, đủ câu trong title, và không thẻ HTML nào của người dùng được thực thi.
                        containsString("title=\"Phục vụ nhanh &lt;b&gt;ngon&lt;/b&gt;, nhân viên thân thiện và quán sạch sẽ thoáng mát\""),
                        containsString(">Phục vụ nhanh &lt;b&gt;ngon&lt;/b&gt;, nhân viên ...</div>"),
                        not(containsString("<b>ngon</b>")),
                        containsString("<span class=\"text-muted\">—</span>"))));
    }

    @Test
    void theReceiptsPageListsTheRatedStoresWithTheirAverage() throws Exception {
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
        when(receiptProcessingService.topRatedStores()).thenReturn(List.of(new StoreRatingDto("Highlands", 3L, 4.33)));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("Cửa hàng được đánh giá"),
                        containsString("Highlands"),
                        containsString(">4,3</span>/5"),
                        containsString("3 lượt"))));
    }

    @Test
    void theReceiptDetailPutsTheFourAiFieldsNextToTheFourSavedOnesAndMarksTheDifferingOnes() throws Exception {
        Receipt receipt = ratedReceipt(7L, "5.0", "Rất ngon");
        ExtractedReceiptDto ai = ExtractedReceiptDto.builder().seller("Highlands").address("12 Nguyễn Trãi")
                .timestamp(LocalDateTime.of(2026, 11, 28, 9, 15)).totalCost(new BigDecimal("125000")).build();
        when(receiptProcessingService.listNewestFirst(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(receipt)));
        when(receiptProcessingService.detailsOf(List.of(receipt))).thenReturn(Map.of(7L, AdminReceiptDetailDto.of(receipt, ai)));

        mockMvc.perform(get("/admin/receipts"))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("data-bs-target=\"#receiptDetail7\""),
                        containsString("id=\"receiptDetail7\""),
                        // AI đọc
                        containsString("<td class=\"ai-value\">Highlands</td>"),
                        containsString("<td class=\"ai-value\">12 Nguyễn Trãi</td>"),
                        containsString("<td class=\"ai-value\">28/11/2026 09:15</td>"),
                        containsString("<td class=\"ai-value\">125.000 VNĐ</td>"),
                        // Người dùng lưu
                        containsString("<td class=\"saved-value\">Highlands Coffee</td>"),
                        containsString("<td class=\"saved-value\">12 Nguyễn Trãi</td>"),
                        containsString("<td class=\"saved-value\">28/11/2026 09:15</td>"),
                        containsString("<td class=\"saved-value\">120.000 VNĐ</td>"),
                        // Tên và tổng tiền khác nhau thì được tô; địa chỉ và ngày giờ trùng nhau thì không.
                        containsString("<tr data-field=\"seller\" class=\"detail-row table-warning field-differs\">"),
                        containsString("<tr data-field=\"total\" class=\"detail-row table-warning field-differs\">"),
                        containsString("<tr data-field=\"address\" class=\"detail-row\">"),
                        containsString("<tr data-field=\"date\" class=\"detail-row\">"),
                        containsString("Rất ngon"))));
    }
}
