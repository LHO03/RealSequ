package com.docversion.web;

import com.docversion.mapper.FilesVersionMapper;
import com.docversion.service.DocumentVersionService;
import com.docversion.service.ForbiddenOperationException;
import com.docversion.text.VersionTextService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.security.Principal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DocumentVersionPreviewTest {

    private final DocumentVersionService service = mock(DocumentVersionService.class);
    private final VersionTextService versionText = mock(VersionTextService.class);
    private final FilesVersionMapper versions = mock(FilesVersionMapper.class);
    private final DocumentVersionController controller =
            new DocumentVersionController(service, versionText, versions);
    private final Principal principal = () -> "owner";

    @Test
    void previewCapsUnicodeCodepointsAndReportsPartialExtraction() {
        String extracted = "x".repeat(199_999) + "😀" + "tail";
        when(service.getVersionContent("owner", "file", "version"))
                .thenReturn(new DocumentVersionService.VersionContent(
                        new byte[]{1}, "file_rev1", "application/pdf"));
        when(versionText.getOrExtract(eq("version"), any())).thenReturn(extracted);
        when(versions.selectTextStatus("version")).thenReturn(VersionTextService.EXTRACTED);
        when(versions.selectTextComplete("version")).thenReturn(false);

        ResponseEntity<DocumentVersionController.PreviewResponse> response =
                controller.getVersionPreview("file", "version", principal);

        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().available()).isTrue();
        assertThat(response.getBody().complete()).isFalse();
        assertThat(response.getBody().truncated()).isTrue();
        assertThat(response.getBody().totalCodepoints()).isEqualTo(200_004);
        assertThat(response.getBody().text()).endsWith("😀");
        assertThat(response.getBody().text().codePointCount(0, response.getBody().text().length()))
                .isEqualTo(200_000);
    }

    @Test
    void unsupportedDocumentHasNoPreviewText() {
        when(service.getVersionContent("owner", "file", "version"))
                .thenReturn(new DocumentVersionService.VersionContent(
                        new byte[]{1}, "file_rev1", "application/octet-stream"));
        when(versions.selectTextStatus("version")).thenReturn(VersionTextService.UNSUPPORTED);

        DocumentVersionController.PreviewResponse preview =
                controller.getVersionPreview("file", "version", principal).getBody();

        assertThat(preview).isNotNull();
        assertThat(preview.available()).isFalse();
        assertThat(preview.status()).isEqualTo(VersionTextService.UNSUPPORTED);
        assertThat(preview.text()).isEmpty();
        assertThat(preview.complete()).isNull();
    }

    @Test
    void authorizationMustSucceedBeforeTextExtraction() {
        when(service.getVersionContent("owner", "file", "version"))
                .thenThrow(new ForbiddenOperationException("권한 없음"));

        assertThatThrownBy(() -> controller.getVersionPreview("file", "version", principal))
                .isInstanceOf(ForbiddenOperationException.class);
        verifyNoInteractions(versionText, versions);
    }

}
