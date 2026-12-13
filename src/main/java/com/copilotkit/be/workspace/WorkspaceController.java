package com.copilotkit.be.workspace;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {
    public record Status(int revision, @NotNull Boolean enabled) {}
    private final WorkspaceCatalog catalog;

    private final McpRegistry mcp;

    public WorkspaceController(WorkspaceCatalog catalog, McpRegistry mcp) {
        this.catalog = catalog;
        this.mcp = mcp;
    }

    public record TestConnection(String url) {}

    @PostMapping("/mcp/test")
    public java.util.List<McpRegistry.Tool> discover(@RequestBody TestConnection input) {
        return mcp.discover(input.url());
    }

    @PostMapping("/mcp")
    public McpRegistry.Entry publishMcp(@RequestBody McpRegistry.Publication input) {
        return mcp.publish(input);
    }

    @GetMapping("/mcp/{id}/tools")
    public java.util.List<McpRegistry.Tool> tools(@PathVariable String id, @RequestParam int revision) {
        return mcp.tools(id, revision);
    }

    @GetMapping("/catalog")
    public WorkspaceCatalog.Catalog catalog() {
        return catalog.catalog();
    }

    @PostMapping("/plugins")
    public PluginManifest.Head publishPlugin(@RequestBody PluginManifest draft) {
        return catalog.publish(draft);
    }

    @PostMapping("/skills")
    public SkillPackage.Summary publishSkill(@RequestBody SkillPackage draft) {
        return catalog.publish(draft);
    }

    @GetMapping("/skills/{id}/versions/{revision}")
    public SkillPackage version(@PathVariable String id, @PathVariable int revision) {
        return catalog.version(id, revision);
    }

    @PutMapping("/{kind:plugins|skills|mcp}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void enabled(@PathVariable String kind, @PathVariable String id, @Valid @RequestBody Status status) {
        catalog.change(kind, id, status.revision(), status.enabled());
    }

    @DeleteMapping("/{kind:plugins|skills|mcp}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String kind, @PathVariable String id, @RequestParam int revision) {
        catalog.change(kind, id, revision, null);
    }
}
