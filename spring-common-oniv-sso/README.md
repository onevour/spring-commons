# spring-common-oniv-sso

Pemeriksaan access token Oniv yang sama untuk semua API: tanda tangan, issuer, masa berlaku, `aud`, `apps` (atau staf),
dan sesi yang belum diakhiri di Oniv. Aturan baru ditambah di library ini; API cukup menaikkan versinya.

```groovy
implementation 'com.github.onevour.spring-commons:spring-common-oniv-sso:<versi>'
```

```java
OnivTokenVerifier verifier = new OnivTokenVerifier(issuer, jwkSetUri, "erp-api", "ERP", StaffAccess::isStaff);
Jwt jwt = verifier.verify(token);
```

- Sesi yang diakhiri di Oniv (misalnya dikeluarkan dari HP): token ditolak paling lambat 60 detik kemudian, API menjawab 401.
- Oniv ditanya (`{issuer}/userinfo`) hanya saat token dipakai, paling sering sekali per menit per token.
- Oniv tidak bisa dihubungi: pengguna tetap masuk.
