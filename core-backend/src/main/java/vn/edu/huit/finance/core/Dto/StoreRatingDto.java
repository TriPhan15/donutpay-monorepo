package vn.edu.huit.finance.core.Dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Một cửa hàng (tên trên hóa đơn) với số giao dịch đã được chấm sao và điểm trung bình, cho trang hóa đơn của quản trị. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class StoreRatingDto {
    private String storeName;
    private Long ratingCount;
    private Double averageRating;
}
