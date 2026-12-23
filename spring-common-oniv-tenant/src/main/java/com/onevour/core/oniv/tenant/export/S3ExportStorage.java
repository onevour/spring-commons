package com.onevour.core.oniv.tenant.export;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketAclRequest;
import software.amazon.awssdk.services.s3.model.GetBucketAclResponse;
import software.amazon.awssdk.services.s3.model.GetBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.Grant;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectCannedACL;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Ekspor pelanggan di bucket S3 (Contabo / AWS) KHUSUS ekspor ({@code onevour.tenant.export.s3.bucket}). Isi ekspor =
 * seluruh data perusahaan, jadi:
 * <ul>
 * <li>bucket wajib privat: {@link #verify()} saat start memeriksa ACL, policy, dan mencoba membaca objek uji tanpa
 * kredensial. Bucket publik / tidak bisa dipastikan = {@link #usable()} false, ekspor memakai tempat lain dan log ERROR;</li>
 * <li>setiap objek ditulis dengan ACL {@code private};</li>
 * <li>pelanggan mengunduh lewat tautan presigned yang berlaku singkat (oniv: 5 menit untuk mulai), S3 melayani Range
 * sehingga unduhan bisa dilanjutkan dan server aplikasi tidak ikut mengalirkan file.</li>
 * </ul>
 * Butuh {@code software.amazon.awssdk:s3} 2.20+ di aplikasi (compileOnly di library).
 */
@Slf4j
public class S3ExportStorage implements TenantExportStorage, java.io.Closeable {

    /** ukuran part unggah multipart (minimum S3 5 MB) */
    static final int UPLOAD_PART = 16 * 1024 * 1024;

    private static final Pattern PUBLIC_POLICY = Pattern.compile("\"Principal\"\\s*:\\s*(\"\\*\"|\\{\\s*\"AWS\"\\s*:\\s*(\"\\*\"|\\[\\s*\"\\*\"))");

    private final S3Client s3;

    private final S3Presigner presigner;

    private final String bucket;

    /** endpoint path-style untuk uji baca tanpa kredensial; null = lewati uji itu */
    private final URI endpoint;

    private volatile boolean usable;

    private volatile String reason = "belum diperiksa";

    public S3ExportStorage(S3Client s3, S3Presigner presigner, String bucket, URI endpoint) {
        this.s3 = Objects.requireNonNull(s3, "s3");
        this.presigner = presigner;
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        this.endpoint = endpoint;
    }

    /** klien path-style (Contabo) dari konfigurasi; kunci kosong = kredensial baku SDK (env / profile) */
    public static S3ExportStorage build(String bucket, URI endpoint, String region, String accessKey, String secretKey) {
        software.amazon.awssdk.auth.credentials.AwsCredentialsProvider credentials = accessKey == null || accessKey.isEmpty()
                ? software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider.create()
                : software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create(accessKey, secretKey));
        software.amazon.awssdk.services.s3.S3Configuration pathStyle = software.amazon.awssdk.services.s3.S3Configuration.builder()
                .pathStyleAccessEnabled(true).build();
        software.amazon.awssdk.regions.Region awsRegion = software.amazon.awssdk.regions.Region.of(region);
        software.amazon.awssdk.services.s3.S3ClientBuilder client = S3Client.builder().region(awsRegion).credentialsProvider(credentials)
                .serviceConfiguration(pathStyle);
        S3Presigner.Builder presigner = S3Presigner.builder().region(awsRegion).credentialsProvider(credentials).serviceConfiguration(pathStyle);
        if (endpoint != null) {
            client.endpointOverride(endpoint);
            presigner.endpointOverride(endpoint);
        }
        return new S3ExportStorage(client.build(), presigner.build(), bucket, endpoint);
    }

    @Override
    public void close() {
        s3.close();
        if (presigner != null) presigner.close();
    }

    @Override
    public boolean usable() {
        return usable;
    }

    /** alasan bucket tidak dipakai (untuk log / status) */
    public String reason() {
        return reason;
    }

    /**
     * pastikan bucket privat. Publik bila: ACL memberi akses ke AllUsers / AuthenticatedUsers, policy berisi Principal
     * "*", atau objek uji bisa dibaca tanpa kredensial. ACL tidak terbaca = tidak bisa dipastikan = tidak dipakai.
     */
    public boolean verify() {
        try {
            GetBucketAclResponse acl = s3.getBucketAcl(GetBucketAclRequest.builder().bucket(bucket).build());
            for (Grant grant : acl.grants()) {
                String uri = grant.grantee() == null ? null : grant.grantee().uri();
                if (uri != null && (uri.endsWith("/AllUsers") || uri.endsWith("/AuthenticatedUsers"))) {
                    return refuse("ACL bucket memberi akses " + grant.permissionAsString() + " ke " + uri);
                }
            }
        } catch (RuntimeException e) {
            return refuse("ACL bucket tidak terbaca (" + e.getMessage() + "), bucket tidak bisa dipastikan privat");
        }
        try {
            String policy = s3.getBucketPolicy(GetBucketPolicyRequest.builder().bucket(bucket).build()).policy();
            if (policy != null && PUBLIC_POLICY.matcher(policy).find()) return refuse("policy bucket berisi Principal \"*\"");
        } catch (S3Exception e) {
            String code = e.awsErrorDetails() == null ? "" : e.awsErrorDetails().errorCode();
            if (!"NoSuchBucketPolicy".equals(code) && e.statusCode() != 404) {
                return refuse("policy bucket tidak terbaca (" + code + "), bucket tidak bisa dipastikan privat");
            }
        }
        String probe = "exports/.probe-" + Long.toHexString(System.nanoTime());
        try {
            s3.putObject(PutObjectRequest.builder().bucket(bucket).key(probe).acl(ObjectCannedACL.PRIVATE).build(), RequestBody.fromString("probe"));
            if (endpoint != null && anonymousRead(probe)) return refuse("objek privat terbaca tanpa kredensial (public sharing bucket aktif?)");
        } catch (RuntimeException e) {
            return refuse("tidak bisa menulis objek uji: " + e.getMessage());
        } finally {
            deleteQuietly(probe);
        }
        usable = true;
        reason = "privat";
        log.info("ekspor tenant memakai bucket {} (privat terverifikasi)", bucket);
        return true;
    }

    private boolean refuse(String why) {
        usable = false;
        reason = why;
        log.error("bucket ekspor {} TIDAK dipakai: {}. File ekspor berisi seluruh data perusahaan; pakai bucket privat khusus ekspor.",
                bucket, why);
        return false;
    }

    private boolean anonymousRead(String key) {
        String base = endpoint.toString().replaceAll("/+$", "");
        for (String url : new String[]{base + "/" + bucket + "/" + key}) {
            try {
                HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
                http.setConnectTimeout(5000);
                http.setReadTimeout(5000);
                int status = http.getResponseCode();
                http.disconnect();
                if (status == 200) return true;
            } catch (IOException e) {
                log.debug("uji baca anonim {} gagal: {}", url, e.getMessage());
            }
        }
        return false;
    }

    @Override
    public OutputStream create(String key) {
        return new MultipartOutput(key);
    }

    @Override
    public InputStream open(String key) throws IOException {
        return open(key, 0);
    }

    @Override
    public InputStream open(String key, long offset) throws IOException {
        GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(bucket).key(key);
        if (offset > 0) request.range("bytes=" + offset + "-");
        try {
            ResponseInputStream<GetObjectResponse> in = s3.getObject(request.build());
            return in;
        } catch (NoSuchKeyException e) {
            throw new java.io.FileNotFoundException(key);
        }
    }

    @Override
    public long size(String key) throws IOException {
        try {
            return s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength();
        } catch (NoSuchKeyException e) {
            throw new java.io.FileNotFoundException(key);
        }
    }

    @Override
    public Optional<URI> presign(String key, Duration ttl, String filename) {
        if (presigner == null) return Optional.empty();
        GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(key)
                .responseContentDisposition("attachment; filename=\"" + filename.replace("\"", "") + "\"")
                .responseContentType("application/zip").build();
        try {
            return Optional.of(presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(ttl).getObjectRequest(get).build())
                    .url().toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("tautan ekspor tidak valid: " + e.getMessage(), e);
        }
    }

    @Override
    public void list(String prefix, Consumer<String> keys) {
        for (S3Object object : s3.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).build()).contents()) {
            keys.accept(object.key());
        }
    }

    /** hapus key itu sendiri dan semua key di bawah {@code prefix/} */
    @Override
    public void deleteAll(String prefix) {
        List<String> keys = new ArrayList<>();
        list(prefix, keys::add);
        for (String key : keys) {
            if (key.equals(prefix) || key.startsWith(prefix.endsWith("/") ? prefix : prefix + "/")) {
                s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
            }
        }
    }

    private void deleteQuietly(String key) {
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        } catch (RuntimeException e) {
            log.warn("objek uji {} tidak terhapus: {}", key, e.getMessage());
        }
    }

    /** unggah multipart per {@value #UPLOAD_PART} byte; close = selesai, gagal = upload dibatalkan */
    private final class MultipartOutput extends OutputStream {
        private final String key;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(UPLOAD_PART);
        private final List<CompletedPart> parts = new ArrayList<>();
        private String uploadId;
        private boolean closed;

        MultipartOutput(String key) {
            this.key = key;
        }

        @Override
        public void write(int b) throws IOException {
            buffer.write(b);
            if (buffer.size() >= UPLOAD_PART) flushPart();
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int offset = off;
            int left = len;
            while (left > 0) {
                int room = UPLOAD_PART - buffer.size();
                int n = Math.min(room, left);
                buffer.write(b, offset, n);
                offset += n;
                left -= n;
                if (buffer.size() >= UPLOAD_PART) flushPart();
            }
        }

        private void flushPart() throws IOException {
            try {
                if (uploadId == null) {
                    uploadId = s3.createMultipartUpload(CreateMultipartUploadRequest.builder().bucket(bucket).key(key)
                            .acl(ObjectCannedACL.PRIVATE).contentType("application/zip").build()).uploadId();
                }
                int number = parts.size() + 1;
                String etag = s3.uploadPart(UploadPartRequest.builder().bucket(bucket).key(key).uploadId(uploadId).partNumber(number).build(),
                        RequestBody.fromBytes(buffer.toByteArray())).eTag();
                parts.add(CompletedPart.builder().partNumber(number).eTag(etag).build());
                buffer.reset();
            } catch (RuntimeException e) {
                abort();
                throw new IOException("unggah ekspor " + key + " gagal: " + e.getMessage(), e);
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                if (uploadId == null) {
                    // ** file kecil: satu PUT
                    s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).acl(ObjectCannedACL.PRIVATE).contentType("application/zip").build(),
                            RequestBody.fromBytes(buffer.toByteArray()));
                    return;
                }
                if (buffer.size() > 0) flushPart();
                s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder().bucket(bucket).key(key).uploadId(uploadId)
                        .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build()).build());
            } catch (RuntimeException e) {
                abort();
                throw new IOException("unggah ekspor " + key + " gagal: " + e.getMessage(), e);
            }
        }

        private void abort() {
            if (uploadId == null) return;
            try {
                s3.abortMultipartUpload(AbortMultipartUploadRequest.builder().bucket(bucket).key(key).uploadId(uploadId).build());
            } catch (RuntimeException e) {
                log.warn("batal unggah {} gagal: {}", key, e.getMessage());
            }
        }
    }

    @Override
    public String toString() {
        return "s3://" + bucket.toLowerCase(Locale.ROOT);
    }
}
