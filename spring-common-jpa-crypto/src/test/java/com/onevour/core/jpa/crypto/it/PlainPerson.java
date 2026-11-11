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

/** sengaja TIDAK di-enhance (regex exclude di build.gradle): fallback dekripsi eager saat load */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "fe_plain_person")
public class PlainPerson {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE)
    private Long id;

    private String name;

    @FieldEncrypt
    @Column(length = 500)
    private String nik;
}
