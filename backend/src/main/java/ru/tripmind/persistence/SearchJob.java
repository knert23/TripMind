package ru.tripmind.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
import java.time.LocalDate;
import java.util.UUID;

/** Подтверждённый поиск. Окончательный статус и время завершения меняются вместе. */
@Entity
@Table(name = "search_jobs")
public class SearchJob {
    public enum Status { PENDING, RUNNING, COMPLETED, PARTIAL, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    private Conversation conversation;

    @Column(name = "origin_city_id", nullable = false, columnDefinition = "text")
    private String originCityId;

    @Column(name = "destination_city_id", nullable = false, columnDefinition = "text")
    private String destinationCityId;

    @Column(name = "outbound_date", nullable = false)
    private LocalDate outboundDate;

    @Column(name = "return_date", nullable = false)
    private LocalDate returnDate;

    @Column(name = "adults", nullable = false)
    private int adults;

    @Column(name = "budget_amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal budgetAmount;

    @Column(name = "budget_currency", nullable = false, length = 3)
    private String budgetCurrency;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "criteria", nullable = false, columnDefinition = "jsonb")
    private String criteria;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "warnings", nullable = false, columnDefinition = "jsonb")
    private String warnings;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "request_owner_kind", length = 7)
    private String requestOwnerKind;

    @Column(name = "request_owner_id")
    private UUID requestOwnerId;

    @Column(name = "request_resource_id")
    private UUID requestResourceId;

    @Column(name = "source_trip_id")
    private UUID sourceTripId;

    @Column(name = "request_key")
    private UUID requestKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "request_body", columnDefinition = "jsonb")
    private String requestBody;

    @Column(name = "nearest_total_amount", precision = 19, scale = 2)
    private BigDecimal nearestTotalAmount;

    protected SearchJob() {
    }

    public SearchJob(Conversation conversation, String originCityId, String destinationCityId, LocalDate
                     outboundDate, LocalDate returnDate, int adults, BigDecimal budgetAmount, String
                     budgetCurrency, String criteria, Status status, String warnings, Instant createdAt,
                     Instant finishedAt) {
        this.conversation = conversation;
        this.originCityId = originCityId;
        this.destinationCityId = destinationCityId;
        this.outboundDate = outboundDate;
        this.returnDate = returnDate;
        this.adults = adults;
        this.budgetAmount = budgetAmount;
        this.budgetCurrency = budgetCurrency;
        this.criteria = criteria;
        this.status = status;
        this.warnings = warnings;
        this.createdAt = createdAt;
        this.finishedAt = finishedAt;
    }

    public void rememberRequest(String ownerKind, UUID ownerId, UUID key, UUID tripId, String body) {
        if (requestKey != null || status != Status.PENDING) {
            throw new IllegalStateException("Only a new pending job may record a request");
        }
        requestOwnerKind = java.util.Objects.requireNonNull(ownerKind);
        requestOwnerId = java.util.Objects.requireNonNull(ownerId);
        requestKey = java.util.Objects.requireNonNull(key);
        sourceTripId = tripId;
        requestResourceId = tripId == null ? conversation.getId() : tripId;
        requestBody = java.util.Objects.requireNonNull(body);
    }

    public UUID getSourceTripId() {
        return sourceTripId;
    }

    public String getRequestBody() {
        return requestBody;
    }

    public BigDecimal getNearestTotalAmount() {
        return nearestTotalAmount;
    }

    public void recordNearestTotal(BigDecimal amount) {
        nearestTotalAmount = amount;
    }

    public void markRunning() {
        status = Status.RUNNING;
    }

    public void finish(Status finalStatus, String warnings, Instant finishedAt) {
        if (finalStatus == Status.PENDING || finalStatus == Status.RUNNING) {
            throw new IllegalArgumentException("Expected a terminal search status");
        }
        this.status = java.util.Objects.requireNonNull(finalStatus);
        this.warnings = java.util.Objects.requireNonNull(warnings);
        this.finishedAt = java.util.Objects.requireNonNull(finishedAt);
    }

    public UUID getId() {
        return id;
    }

    public Conversation getConversation() {
        return conversation;
    }

    public String getOriginCityId() {
        return originCityId;
    }

    public String getDestinationCityId() {
        return destinationCityId;
    }

    public LocalDate getOutboundDate() {
        return outboundDate;
    }

    public LocalDate getReturnDate() {
        return returnDate;
    }

    public int getAdults() {
        return adults;
    }

    public BigDecimal getBudgetAmount() {
        return budgetAmount;
    }

    public String getBudgetCurrency() {
        return budgetCurrency;
    }

    public String getCriteria() {
        return criteria;
    }

    public Status getStatus() {
        return status;
    }

    public String getWarnings() {
        return warnings;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }
}
