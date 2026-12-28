package ru.tripmind.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Временный вариант. При неполных исходных данных итоговая сумма отсутствует. */
@Entity
@Table(name = "search_options")
public class SearchOption {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "search_id", nullable = false)
    private SearchJob search;

    @Column(name = "position", nullable = false)
    private int position;

    @Column(name = "title", nullable = false, length = 255)
    private String title;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "outbound_segments", columnDefinition = "jsonb")
    private String outboundSegments;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "inbound_segments", columnDefinition = "jsonb")
    private String inboundSegments;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "stay", columnDefinition = "jsonb")
    private String stay;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "price_snapshot", nullable = false, columnDefinition = "jsonb")
    private String priceSnapshot;

    @Column(name = "total_amount", precision = 19, scale = 2)
    private BigDecimal totalAmount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "sources", nullable = false, columnDefinition = "jsonb")
    private String sources;

    @Column(name = "reason", columnDefinition = "text")
    private String reason;

    @Column(name = "checked_at", nullable = false)
    private Instant checkedAt;

    protected SearchOption() {
    }

    public SearchOption(SearchJob search, int position, String title, String outboundSegments, String
                        inboundSegments, String stay, String priceSnapshot, BigDecimal totalAmount, String
                        currency, String sources, String reason, Instant checkedAt) {
        this.search = search;
        this.position = position;
        this.title = title;
        this.outboundSegments = outboundSegments;
        this.inboundSegments = inboundSegments;
        this.stay = stay;
        this.priceSnapshot = priceSnapshot;
        this.totalAmount = totalAmount;
        this.currency = currency;
        this.sources = sources;
        this.reason = reason;
        this.checkedAt = checkedAt;
    }

    public UUID getId() {
        return id;
    }

    public SearchJob getSearch() {
        return search;
    }

    public int getPosition() {
        return position;
    }

    public String getTitle() {
        return title;
    }

    public String getOutboundSegments() {
        return outboundSegments;
    }

    public String getInboundSegments() {
        return inboundSegments;
    }

    public String getStay() {
        return stay;
    }

    public String getPriceSnapshot() {
        return priceSnapshot;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getSources() {
        return sources;
    }

    public String getReason() {
        return reason;
    }

    public Instant getCheckedAt() {
        return checkedAt;
    }
}
