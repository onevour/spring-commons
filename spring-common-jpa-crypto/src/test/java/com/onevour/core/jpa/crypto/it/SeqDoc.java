package com.onevour.core.jpa.crypto.it;

import com.onevour.core.jpa.crypto.FieldEncrypt;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Table;

/** entity di-enhance dengan id SEQUENCE: ciphertext terikat id baris sejak INSERT */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "fe_seq_doc")
public class SeqDoc {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE)
    private Long id;

    @FieldEncrypt
    @Column(length = 500)
    private String secretNote;
}
