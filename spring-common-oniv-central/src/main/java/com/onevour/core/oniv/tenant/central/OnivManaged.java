package com.onevour.core.oniv.tenant.central;

/**
 * Company dan site hanya dibuat, dihapus dan diganti namanya di admin Oniv Account; aplikasi menerimanya lewat
 * provisioning (ADD_SITE, UPDATE_SITE). Aturan dan pesan yang sama untuk semua aplikasi: aplikasi memanggil
 * {@link #changed} di layanan CRUD company / site-nya dan menolak dengan exception 403 miliknya sendiri, membawa
 * {@link #CODE} bila exception itu punya kode. Pengaturan lain milik aplikasi (alamat, akun, nomor seri) tetap di aplikasi.
 */
public final class OnivManaged {

    /** kode error (errors.code) penolakan karena data dikelola di oniv */
    public static final String CODE = "ONIV_MANAGED";

    public static final String WHERE = "admin Oniv Account";

    private OnivManaged() {
    }

    /** nilai yang tidak dikirim (null) dianggap tidak diubah; beda huruf besar / spasi tepi juga dianggap sama */
    public static boolean changed(String requested, String stored) {
        if (requested == null) return false;
        String a = requested.trim();
        String b = stored == null ? "" : stored.trim();
        return !a.equalsIgnoreCase(b);
    }

    /** nilai bukan teks (mis. status aktif, id company induk berupa angka): null = tidak diubah, selain itu harus sama persis */
    public static boolean changed(Object requested, Object stored) {
        if (requested == null) return false;
        if (requested instanceof String && (stored == null || stored instanceof String)) return changed((String) requested, (String) stored);
        return !requested.equals(stored);
    }

    /** mis. "Nama site diubah di admin Oniv Account" */
    public static String changedMessage(String label) {
        return label + " diubah di " + WHERE;
    }

    /** mis. "Site baru dibuat di admin Oniv Account" */
    public static String createMessage(String what) {
        return what + " baru dibuat di " + WHERE;
    }

    public static String deleteMessage(String what) {
        return what + " dihapus atau dinonaktifkan di " + WHERE;
    }

    /** nama dari oniv: spasi tepi dibuang, kosong = null (tidak mengubah apa pun), dipotong ke panjang kolom aplikasi */
    public static String name(String value, int maxLength) {
        if (value == null) return null;
        String t = value.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLength ? t.substring(0, maxLength) : t;
    }
}
