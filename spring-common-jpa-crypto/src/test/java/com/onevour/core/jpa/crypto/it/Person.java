package com.onevour.core.jpa.crypto.it;

import com.onevour.core.jpa.crypto.FieldEncrypt;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Table;

/** entity di-enhance (IDENTITY: nilai hasil INSERT tidak terikat id baris) */
@Getter
@Setter
@ToString
@NoArgsConstructor
@Entity
@Table(name = "fe_person")
public class Person {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;

    @FieldEncrypt(blindIndex = "nikHash")
    @Column(name = "nik_ktp", length = 500)
    private String nik;

    @Column(name = "nik_hash", length = 64)
    private String nikHash;

    @FieldEncrypt
    @Column(length = 500)
    private String npwp;

    public Person(String name, String nik, String npwp) {
        this.name = name;
        this.nik = nik;
        this.npwp = npwp;
    }
}
