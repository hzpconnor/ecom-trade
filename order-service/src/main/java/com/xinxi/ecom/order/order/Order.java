package com.xinxi.ecom.order.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "orders")
public class Order {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "order_no", nullable = false, length = 20)
    private String orderNo;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private OrderStatus status;

    @Column(name = "items_total_cents", nullable = false)
    private long itemsTotalCents;

    @Column(name = "promotion_discount_cents", nullable = false)
    private long promotionDiscountCents;

    @Column(name = "coupon_discount_cents", nullable = false)
    private long couponDiscountCents;

    @Column(name = "discount_total_cents", nullable = false)
    private long discountTotalCents;

    @Column(name = "payable_cents", nullable = false)
    private long payableCents;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "coupon_code", length = 32)
    private String couponCode;

    @Column(name = "payment_id")
    private UUID paymentId;

    /**
     * Snapshot of the delivery address as JSON, see {@code com.xinxi.ecom.commons.model.Address}.
     */
    @Column(name = "shipping_address", nullable = false, columnDefinition = "text")
    private String shippingAddressJson;

    @Column(name = "remark", length = 200)
    private String remark;

    @Column(name = "cancel_reason", length = 200)
    private String cancelReason;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "shipped_at")
    private Instant shippedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "refunded_at")
    private Instant refundedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public UUID getUserId() {
        return userId;
    }

    public void setUserId(UUID userId) {
        this.userId = userId;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public void setStatus(OrderStatus status) {
        this.status = status;
    }

    public long getItemsTotalCents() {
        return itemsTotalCents;
    }

    public void setItemsTotalCents(long itemsTotalCents) {
        this.itemsTotalCents = itemsTotalCents;
    }

    public long getPromotionDiscountCents() {
        return promotionDiscountCents;
    }

    public void setPromotionDiscountCents(long promotionDiscountCents) {
        this.promotionDiscountCents = promotionDiscountCents;
    }

    public long getCouponDiscountCents() {
        return couponDiscountCents;
    }

    public void setCouponDiscountCents(long couponDiscountCents) {
        this.couponDiscountCents = couponDiscountCents;
    }

    public long getDiscountTotalCents() {
        return discountTotalCents;
    }

    public void setDiscountTotalCents(long discountTotalCents) {
        this.discountTotalCents = discountTotalCents;
    }

    public long getPayableCents() {
        return payableCents;
    }

    public void setPayableCents(long payableCents) {
        this.payableCents = payableCents;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public void setCouponCode(String couponCode) {
        this.couponCode = couponCode;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public void setPaymentId(UUID paymentId) {
        this.paymentId = paymentId;
    }

    public String getShippingAddressJson() {
        return shippingAddressJson;
    }

    public void setShippingAddressJson(String shippingAddressJson) {
        this.shippingAddressJson = shippingAddressJson;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(Instant paidAt) {
        this.paidAt = paidAt;
    }

    public Instant getShippedAt() {
        return shippedAt;
    }

    public void setShippedAt(Instant shippedAt) {
        this.shippedAt = shippedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(Instant cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public Instant getRefundedAt() {
        return refundedAt;
    }

    public void setRefundedAt(Instant refundedAt) {
        this.refundedAt = refundedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public int getVersion() {
        return version;
    }
}
