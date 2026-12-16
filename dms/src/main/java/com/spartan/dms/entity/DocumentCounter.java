package com.spartan.dms.entity;

import jakarta.persistence.*;
import lombok.*;

/**
 * Last number handed out for a document series (only "INVOICE" today).
 * The row is locked while a bill is being saved, so two people billing at the
 * same moment wait for each other instead of getting the same number, and the
 * number of a deleted bill is never given out again.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "document_counters")
public class DocumentCounter {

    @Id
    @Column(name = "counter_name", length = 40)
    private String name;

    @Column(name = "last_value_used", nullable = false)
    private Long lastValue;
}
