package ae.vattool.ingestion.clientfile;

import ae.vattool.platform.security.AccessControl;
import ae.vattool.platform.security.Permission;
import ae.vattool.platform.web.DomainException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * A client's own files: read one for mapping, check what it would load, and load it through a saved layout. The
 * file is sent with each step, so nothing half-mapped is kept on the server between them.
 */
@RestController
@RequestMapping("/api/entities/{id}/client-files")
public class ClientFileController {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ClientFileService clientFiles;
    private final AccessControl access;

    public ClientFileController(ClientFileService clientFiles, AccessControl access) {
        this.clientFiles = clientFiles;
        this.access = access;
    }

    @FunctionalInterface
    private interface WithFile<T> {
        T apply(Path file);
    }

    @PostMapping(path = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ClientFileService.Preview preview(@PathVariable UUID id, @RequestPart("file") MultipartFile file, @RequestParam String kind,
                                             @RequestParam(required = false) String sheet, @RequestParam(required = false) Integer headerRow,
                                             @RequestParam(required = false) String encoding) {
        access.require(id, Permission.EDIT_DATA);
        return spooled(file, path -> clientFiles.preview(id, kind, file.getOriginalFilename(), path, blankToNull(sheet), headerRow, blankToNull(encoding)));
    }

    @PostMapping(path = "/check", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ClientFileService.CheckResult check(@PathVariable UUID id, @RequestPart("file") MultipartFile file, @RequestParam String kind,
                                               @RequestParam String layout, @RequestParam(required = false) UUID layoutId) {
        access.require(id, Permission.EDIT_DATA);
        FileLayout spec = parse(layout);
        return spooled(file, path -> clientFiles.check(id, kind, file.getOriginalFilename(), path, spec, layoutId));
    }

    @PostMapping(path = "/load", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ClientFileService.LoadOutcome load(@PathVariable UUID id, @RequestPart("file") MultipartFile file, @RequestParam String kind,
                                              @RequestParam String layout, @RequestParam(required = false) UUID layoutId,
                                              @RequestParam(required = false) String name, @RequestParam(required = false) String note,
                                              @RequestParam(defaultValue = "false") boolean removeEarlier) {
        access.require(id, Permission.EDIT_DATA);
        FileLayout spec = parse(layout);
        return spooled(file, path -> clientFiles.load(id, kind, file.getOriginalFilename(), path, "UPLOAD", spec, layoutId, name, note, removeEarlier));
    }

    @GetMapping("/layouts")
    public List<ClientFileService.LayoutView> layouts(@PathVariable UUID id) {
        access.require(id, Permission.VIEW);
        return clientFiles.layouts(id);
    }

    @GetMapping("/layouts/{layoutId}")
    public ClientFileService.LayoutHistory layout(@PathVariable UUID id, @PathVariable UUID layoutId) {
        access.require(id, Permission.VIEW);
        // Row-level security only separates tenants, so the link to this entity is checked in the query.
        return clientFiles.history(id, layoutId);
    }

    private static FileLayout parse(String layout) {
        try {
            FileLayout spec = JSON.readValue(layout, FileLayout.class);
            if (spec == null) {
                throw DomainException.invalid("LAYOUT_INVALID", "The layout is empty");
            }
            return spec;
        } catch (JacksonException e) {
            throw DomainException.invalid("LAYOUT_INVALID", "The layout could not be read: " + e.getOriginalMessage());
        }
    }

    /** The upload goes to disk rather than memory, so a large file costs no more heap than a small one. */
    private static <T> T spooled(MultipartFile file, WithFile<T> work) {
        Path spooled = null;
        try {
            spooled = Files.createTempFile("client-file-", ".tmp");
            file.transferTo(spooled);
            return work.apply(spooled);
        } catch (IOException e) {
            throw DomainException.invalid("FILE_UNREADABLE", "The file could not be read: " + e.getMessage());
        } finally {
            if (spooled != null) {
                try {
                    Files.deleteIfExists(spooled);
                } catch (IOException ignored) {
                    // A temporary file left behind is removed with the rest of the temporary directory.
                }
            }
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
