package com.onevour.core.oniv.tenant.export;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketAclRequest;
import software.amazon.awssdk.services.s3.model.GetBucketAclResponse;
import software.amazon.awssdk.services.s3.model.GetBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.GetBucketPolicyResponse;
import software.amazon.awssdk.services.s3.model.Grant;
import software.amazon.awssdk.services.s3.model.Grantee;
import software.amazon.awssdk.services.s3.model.ObjectCannedACL;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.Type;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** bucket ekspor: hanya bucket yang terbukti privat yang dipakai; semua objek ditulis privat */
class S3ExportStorageTest {

    private final S3Client s3 = mock(S3Client.class);

    @Test
    void shouldRefuseBucketWhoseAclGrantsEveryone() {
        // Arrange
        when(s3.getBucketAcl(any(GetBucketAclRequest.class))).thenReturn(acl("http://acs.amazonaws.com/groups/global/AllUsers"));
        S3ExportStorage storage = new S3ExportStorage(s3, null, "csa", null);

        // Act
        boolean ok = storage.verify();

        // Assert
        assertThat(ok).isFalse();
        assertThat(storage.usable()).isFalse();
        assertThat(storage.reason()).contains("AllUsers");
        verify(s3, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void shouldRefuseBucketWithPublicPolicyOrUnreadableAcl() {
        // Arrange: policy Principal "*"
        when(s3.getBucketAcl(any(GetBucketAclRequest.class))).thenReturn(acl(null));
        when(s3.getBucketPolicy(any(GetBucketPolicyRequest.class))).thenReturn(GetBucketPolicyResponse.builder()
                .policy("{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\": {\"AWS\": [\"*\"]},\"Action\":\"s3:GetObject\"}]}").build());
        S3ExportStorage publicPolicy = new S3ExportStorage(s3, null, "b", null);

        // Act + Assert
        assertThat(publicPolicy.verify()).isFalse();
        assertThat(publicPolicy.reason()).contains("Principal");

        // ** ACL tidak terbaca = tidak bisa dipastikan privat = tidak dipakai
        S3Client denied = mock(S3Client.class);
        when(denied.getBucketAcl(any(GetBucketAclRequest.class))).thenThrow(S3Exception.builder().statusCode(403).message("AccessDenied").build());
        S3ExportStorage unknown = new S3ExportStorage(denied, null, "b", null);
        assertThat(unknown.verify()).isFalse();
        assertThat(unknown.usable()).isFalse();
    }

    @Test
    void shouldRefuseBucketWhenPrivateObjectIsReadableAnonymously() throws Exception {
        // Arrange: endpoint yang mengembalikan isi objek tanpa kredensial (public sharing bucket aktif)
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 5);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("probe".getBytes());
            }
        });
        server.start();
        try {
            privateBucket();
            S3ExportStorage storage = new S3ExportStorage(s3, null, "b", URI.create("http://127.0.0.1:" + server.getAddress().getPort()));

            // Act
            boolean ok = storage.verify();

            // Assert: objek uji tetap dihapus
            assertThat(ok).isFalse();
            assertThat(storage.reason()).contains("tanpa kredensial");
            verify(s3).deleteObject(any(DeleteObjectRequest.class));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldUsePrivateBucketAndWriteEveryObjectPrivate() throws Exception {
        // Arrange
        privateBucket();
        when(s3.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(CreateMultipartUploadResponse.builder().uploadId("u1").build());
        when(s3.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(UploadPartResponse.builder().eTag("e").build());
        when(s3.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenReturn(CompleteMultipartUploadResponse.builder().build());
        S3ExportStorage storage = new S3ExportStorage(s3, null, "oniv-export-dev", null);

        // Act
        boolean ok = storage.verify();
        try (OutputStream small = storage.create("exports/HR/7/a.zip")) {
            small.write(new byte[10]);
        }
        try (OutputStream big = storage.create("exports/HR/7/b.zip")) {
            big.write(new byte[20 * 1024 * 1024]);
        }

        // Assert: objek uji + file kecil lewat PUT privat; file besar multipart privat (2 part)
        assertThat(ok).isTrue();
        assertThat(storage.usable()).isTrue();
        org.mockito.ArgumentCaptor<PutObjectRequest> puts = org.mockito.ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3, times(2)).putObject(puts.capture(), any(RequestBody.class));
        assertThat(puts.getAllValues()).extracting(PutObjectRequest::acl).containsOnly(ObjectCannedACL.PRIVATE);
        org.mockito.ArgumentCaptor<CreateMultipartUploadRequest> multipart = org.mockito.ArgumentCaptor.forClass(CreateMultipartUploadRequest.class);
        verify(s3).createMultipartUpload(multipart.capture());
        assertThat(multipart.getValue().acl()).isEqualTo(ObjectCannedACL.PRIVATE);
        verify(s3, times(2)).uploadPart(any(UploadPartRequest.class), any(RequestBody.class));
    }

    @Test
    void shouldPresignShortLivedDownloadLinkWithFileName() {
        // Arrange: presigner nyata dengan kunci palsu (tanpa jaringan)
        S3Presigner presigner = S3Presigner.builder().region(Region.of("default"))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-key", "test-secret")))
                .endpointOverride(URI.create("https://s3.example.test"))
                .serviceConfiguration(software.amazon.awssdk.services.s3.S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
        S3ExportStorage storage = new S3ExportStorage(s3, presigner, "oniv-export-dev", null);

        // Act
        String url = storage.presign("exports/HR/7/a.zip", Duration.ofMinutes(5), "QATS-a.zip").get().toString();

        // Assert
        assertThat(url).startsWith("https://s3.example.test/oniv-export-dev/exports/HR/7/a.zip?")
                .contains("X-Amz-Expires=300").contains("response-content-disposition=attachment").contains("QATS-a.zip");
        assertThat(new S3ExportStorage(s3, null, "b", null).presign("k", Duration.ofMinutes(5), "x.zip")).isEmpty();
    }

    private void privateBucket() {
        when(s3.getBucketAcl(any(GetBucketAclRequest.class))).thenReturn(acl(null));
        when(s3.getBucketPolicy(any(GetBucketPolicyRequest.class))).thenThrow(S3Exception.builder().statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchBucketPolicy").build()).build());
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenReturn(PutObjectResponse.builder().build());
    }

    private static GetBucketAclResponse acl(String groupUri) {
        Grant owner = Grant.builder().grantee(Grantee.builder().type(Type.CANONICAL_USER).id("owner").build()).permission("FULL_CONTROL").build();
        if (groupUri == null) return GetBucketAclResponse.builder().grants(List.of(owner)).build();
        Grant everyone = Grant.builder().grantee(Grantee.builder().type(Type.GROUP).uri(groupUri).build()).permission("READ").build();
        return GetBucketAclResponse.builder().grants(List.of(owner, everyone)).build();
    }
}
