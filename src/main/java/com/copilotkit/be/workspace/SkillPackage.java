package com.copilotkit.be.workspace;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** A complete published package. Files stay opaque unless they are SKILL.md or a linked text reference. */
public record SkillPackage(String id, int revision, String name, String slug, List<String> tags, List<File> files) {
    public record File(String path, byte[] data) {}
    public record Summary(String id, int revision, String name, String description, String slug, List<String> tags,
                          boolean enabled, boolean system) {
        Summary enabled(boolean value) {
            return new Summary(id, revision, name, description, slug, tags, value, system);
        }
    }
    record Document(String description, String instructions) {}

    private static final Pattern FRONT = Pattern.compile("\\A\\uFEFF?---[ \\t]*\\r?\\n(.*?)\\r?\\n---[ \\t]*(?:\\r?\\n|\\z)", Pattern.DOTALL);
    private static final Pattern LINK = Pattern.compile("\\]\\(<?(?:\\./)?(references/[^\\s)>#?]+)(?:#[^\\s)>]*)?>?\\)");
    private static final Pattern DEVICE = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?");
    private static final int MAX_INSTRUCTIONS = 65_536;

    private static void check(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static String text(File file) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.data())).toString();
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException(file.path() + " 必须是 UTF-8 文本。");
        }
    }

    private static void validatePath(String path) {
        check(path != null && path.length() <= 1024 && !path.matches("(?s).*[\\\\:\\x00-\\x1f\\x7f].*"), "文件路径无效。");
        for (String segment : path.split("/", -1)) {
            check(!segment.isEmpty() && !segment.endsWith(".") && !segment.endsWith(" ")
                    && !DEVICE.matcher(segment).matches(), "请使用安全的文件相对路径。");
        }
    }

    private Map<String, File> validatedFiles() {
        check(files != null && !files.isEmpty() && files.size() <= 200, "Skill 需包含 1 到 200 个文件。");
        int size = 0;
        var byPath = new HashMap<String, File>();
        var normalized = new HashSet<String>();
        for (File file : files) {
            check(file != null && file.data() != null && file.data().length <= 2 * 1024 * 1024, "单文件不能超过 2 MiB。");
            size += file.data().length;
            check(size <= 20 * 1024 * 1024, "文件包不能超过 20 MiB。");
            validatePath(file.path());
            var key = Normalizer.normalize(file.path(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            check(normalized.add(key), "文件路径重复。");
            byPath.put(file.path(), file);
        }
        for (String path : normalized) {
            for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
                check(!normalized.contains(path.substring(0, i)), "文件不能同时作为目录。");
            }
        }
        check(byPath.containsKey("SKILL.md"), "文件包缺少 SKILL.md。");
        return byPath;
    }

    private String description(String frontmatter) {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(8);
        options.setCodePointLimit(MAX_INSTRUCTIONS);
        try {
            Object data = new Yaml(new SafeConstructor(options)).load(frontmatter);
            if (!(data instanceof Map<?, ?> fields) || !slug.equals(fields.get("name"))
                    || !(fields.get("description") instanceof String description)
                    || description.isBlank() || description.codePointCount(0, description.length()) > 1024) {
                throw new IllegalArgumentException("请检查 SKILL.md 的名称、目录和描述。");
            }
            return description.strip();
        } catch (YAMLException error) {
            throw new IllegalArgumentException("SKILL.md 的 YAML 格式无效。");
        }
    }

    Document document() {
        check(name != null && !name.isBlank() && name.length() <= 160, "请填写 Skill 名称。");
        check(slug != null && slug.codePointCount(0, slug.length()) <= 64
                && slug.matches("(?!.*[\\p{Lu}\\p{Lt}])[\\p{L}\\p{N}]+(?:-[\\p{L}\\p{N}]+)*"), "Skill 目录名称无效。");
        check(tags != null && tags.size() <= 50 && tags.stream().allMatch(t -> t != null && t.length() <= 100), "标签无效。");
        var byPath = validatedFiles();
        String source = text(byPath.get("SKILL.md"));
        var front = FRONT.matcher(source);
        check(front.lookingAt(), "请在 SKILL.md 开头填写 YAML 信息。");
        String description = description(front.group(1));
        String body = source.substring(front.end()).strip();
        check(!body.isBlank(), "请填写 Skill 的工作流指令。");
        check(body.length() <= MAX_INSTRUCTIONS, "Skill 指令过长。");
        var result = new StringBuilder(body);
        var linked = new HashSet<String>();
        var links = LINK.matcher(body);
        while (links.find()) {
            String path;
            try {
                path = URLDecoder.decode(links.group(1).replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("参考文档链接编码无效。");
            }
            check(byPath.containsKey(path), "找不到参考文档 " + path + "，请补充文件或移除链接。");
            if (linked.add(path) && path.matches("(?i).*\\.(md|mdx|markdown|txt)$")) {
                result.append("\n\n[").append(path).append("]\n").append(text(byPath.get(path)));
                check(result.length() <= MAX_INSTRUCTIONS, "指令和引用的参考文档合计不能超过 65536 个字符。");
            }
        }
        return new Document(description, result.toString());
    }
}
