package com.spartan.dms.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** Account Manager oru DP ku call panna oru entry. Problem irundhaa issueStatus = OPEN, mudinjadhum RESOLVED. */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "dp_care_logs", indexes = {
        @Index(name = "idx_dp_care_distributor", columnList = "distributor_id"),
        @Index(name = "idx_dp_care_issue_status", columnList = "issue_status")})
public class DpCareLog extends BaseEntity {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "distributor_id", nullable = false)
    private Distributor distributor;

    @Column(name = "call_status", nullable = false, length = 20)
    private String callStatus;          // REACHED | NO_ANSWER | WRONG_NUMBER | CALL_LATER

    @Column(name = "issue_type", length = 40)
    private String issueType;

    @Column(name = "issue_status", length = 12)
    private String issueStatus;         // OPEN | RESOLVED (issue illana null)

    @Column(name = "remarks", length = 1000)
    private String remarks;

    @Column(name = "next_call")
    private LocalDate nextCall;

    @Column(name = "by_user", nullable = false, length = 50)
    private String byUser;

    @Column(name = "by_name", length = 100)
    private String byName;

    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    @Column(name = "resolved_by", length = 100)
    private String resolvedBy;

    @Column(name = "resolution", length = 1000)
    private String resolution;
}
