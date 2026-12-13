package com.copilotkit.be.workspace;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PluginManifest(String id, int revision, String name, String description, String icon,
                             Map<String, Resource> resources, List<Command> commands) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Resource(String type, String target, Integer revision) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Command(String id, String name, String description, String icon, List<String> aliases,
                          String resource, String select, String submit, Boolean editable, String exclusiveGroup) {}
    public record Head(PluginManifest manifest, boolean enabled, boolean system) {}

    private static boolean identifier(String value) {
        return value != null && value.matches("[\\w.:-]{1,160}") && !value.equals("__proto__");
    }

    private static boolean nameValid(String name) {
        return name != null && !name.isBlank() && name.length() <= 160;
    }

    private static boolean validInfo(String name, String description, String icon) {
        return nameValid(name) && (description == null || description.length() <= 500) && (icon == null || icon.length() <= 32);
    }

    private static boolean validResource(Resource resource, Predicate<Resource> available) {
        if (resource == null || !identifier(resource.target()) || resource.type() == null) return false;
        return switch (resource.type()) {
            case "skill" -> resource.revision() != null && resource.revision() > 0
                    && (resource.target().equals("risk-check") ? resource.revision() == 3 : available.test(resource));
            case "agent" -> resource.target().equals("research-analyst") && Objects.equals(resource.revision(), 2);
            case "fund.directory" -> resource.target().equals("fund-catalog") && resource.revision() == null;
            case "mcp" -> available.test(resource);
            case "clock" -> resource.target().equals("local-time") && resource.revision() == null;
            default -> false;
        };
    }

    private boolean validCommand(Command c) {
        if (c == null || !identifier(c.id()) || !validInfo(c.name(), c.description(), c.icon())
                || !identifier(c.resource()) || !resources.containsKey(c.resource()) || c.select() == null
                || c.aliases() != null && (c.aliases().size() > 50 || !c.aliases().stream().allMatch(PluginManifest::nameValid))
                || c.editable() != null && !c.select().equals("picker")
                || c.exclusiveGroup() != null && !identifier(c.exclusiveGroup())) return false;
        Resource r = resources.get(c.resource());
        return switch (c.select()) {
            case "reference" -> "text".equals(c.submit()) || "reference".equals(c.submit())
                    && (r.type().equals("skill") || r.type().equals("agent") && "agent".equals(c.exclusiveGroup()));
            case "action" -> r.type().equals("clock") && c.submit() == null && c.exclusiveGroup() == null;
            case "picker" -> (r.type().equals("mcp") || r.type().equals("fund.directory"))
                    && ("prepare".equals(c.submit()) || "text".equals(c.submit()));
            default -> false;
        };
    }

    PluginManifest publish(Predicate<Resource> available) {
        if (!validInfo(name, description, icon) || resources == null || resources.isEmpty() || resources.size() > 100
                || commands == null || commands.size() > 200) throw new IllegalArgumentException("请填写插件名称并至少添加一个资源。");
        resources.forEach((key, resource) -> {
            if (!identifier(key) || !validResource(resource, available)) throw new IllegalArgumentException("资源不存在、已停用或版本不可用。");
        });
        var ids = new HashSet<String>();
        for (Command command : commands) {
            if (!validCommand(command) || !ids.add(command.id())) throw new IllegalArgumentException("命令重复或资源与操作不匹配。");
        }
        return new PluginManifest(id, revision + 1, name.strip(), description, icon, resources, commands);
    }
}
