package com.org;

import com.excel.CJExcelUtil;
import com.org.data.OrgData;
import com.yd.utils.common.ExcelReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 按机构切换 Excel 检查 Query 配置中的旧机构编码和名称，生成更新脚本。 */
public class CheckQueryConfigSql {
    private static final Logger log = LoggerFactory.getLogger(CheckQueryConfigSql.class);
    private static final String DEFAULT_JDBC_SERVER = "jdbc:mysql://tlwl-uat-mysql.k8s.local:3306/";
    // 仅检查业务表达式及展示配置，避免改动查询标识、权限类型和历史记录。
    private static final List<ConfigTable> TABLES = Arrays.asList(
            new ConfigTable("query_base_register", null, "query_name", "order_str", "group_str",
                    "load_javascript", "success_javascript", "query_config", "down_file_name", "api_config"),
            new ConfigTable("query_base_columns", "ui_order_no", "back_column", "ui_column_name"),
            new ConfigTable("query_base_table", "table_order_no", "table_id", "table_name", "join_condition"),
            new ConfigTable("query_base_where", "ui_order_no", "ui_column_id", "ui_column_name",
                    "default_value", "low_value", "high_value", "constraint_condition"),
            new ConfigTable("query_new_register", null, "query_name", "order_str", "group_str",
                    "load_javascript", "success_javascript", "down_file_name", "api_config"),
            new ConfigTable("query_new_columns", "order_no", "back_column", "ui_column_name"),
            new ConfigTable("query_new_table", "order_no", "table_id", "join_condition"),
            new ConfigTable("query_new_where", "order_no", "column_id", "where_name", "sql_condition", "set_config"),
            new ConfigTable("query_new_where_param", "order_no", "where_name", "default_value"));

    public static void main(String[] args) throws Exception {
        if (args.length > 2) {
            throw new IllegalArgumentException("用法：CheckQueryConfigSql [机构切换Excel] [输出SQL文件]");
        }
        Path desktop = Paths.get(System.getProperty("user.home"), "Desktop");
        Path excel = args.length == 0 ? desktop.resolve("1.xlsx") : Paths.get(args[0]);
        Path output = args.length == 2 ? Paths.get(args[1])
                : desktop.resolve("switchOrg").resolve("update_query_config_" + System.currentTimeMillis() + ".sql");
        if (!Files.isRegularFile(excel)) {
            throw new IllegalArgumentException("机构切换 Excel 不存在：" + excel.toAbsolutePath());
        }
        Map<String, String> mappings = readMappings(excel.toString());
        Pattern pattern = Pattern.compile(mappings.keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(CheckQueryConfigSql::mappingPattern)
                .collect(Collectors.joining("|")));

        List<String> updates = new ArrayList<>();
        updates.add("-- Query 机构切换修复 SQL。每条语句按主键和原值定位，请核对命中内容。");
        try (Connection connection = openConnection()) {
            connection.setReadOnly(true);
            log.info("检查 Query 配置，机构映射数={}，表数={}，输出文件={}", mappings.size(), TABLES.size(), output);
            for (ConfigTable table : TABLES) {
                try {
                    int before = updates.size();
                    checkTable(connection, table, mappings, pattern, updates);
                    log.info("Query 配置检查完成，表={}，命中字段数={}", table.name, updates.size() - before);
                } catch (SQLException e) {
                    log.error("Query 配置检查失败，表={}", table.name, e);
                    throw e;
                }
            }
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, updates, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        log.info("Query 更新 SQL 已生成，语句数={}，文件={}", updates.size() - 1, output);
    }

    private static Connection openConnection() throws Exception {
        String url = System.getenv("QUERY_JDBC_URL");
        if (url != null && !url.trim().isEmpty()) {
            log.info("使用 QUERY_JDBC_URL 指定的 Query 数据源");
            return DriverManager.getConnection(url.trim(), requiredEnv("QUERY_JDBC_USER"),
                    requiredEnv("QUERY_JDBC_PASSWORD"));
        }

        Properties config = new Properties();
        try (InputStream input = CheckQueryConfigSql.class.getResourceAsStream("/config.properties")) {
            if (input == null) {
                throw new IllegalStateException("找不到 config.properties，无法读取 UAT 数据库账号");
            }
            config.load(input);
        }
        // 只复用项目配置里同一台 UAT MySQL 的账号，查询目标固定为 query 元数据库。
        String user = config.getProperty("user", "").trim();
        String password = config.getProperty("password");
        if (!config.getProperty("jdbcUrl", "").startsWith(DEFAULT_JDBC_SERVER) || user.isEmpty() || password == null) {
            throw new IllegalStateException("config.properties 缺少默认 UAT 连接配置，请设置 QUERY_JDBC_URL、"
                    + "QUERY_JDBC_USER 和 QUERY_JDBC_PASSWORD");
        }
        log.info("使用默认 UAT Query 数据源 {}query，用户={}", DEFAULT_JDBC_SERVER, user);
        return DriverManager.getConnection(DEFAULT_JDBC_SERVER + "query?characterEncoding=UTF-8&serverTimezone=Asia/Shanghai",
                user, password);
    }

    private static Map<String, String> readMappings(String excelPath) throws Exception {
        ExcelReader reader = new ExcelReader(Paths.get(excelPath).toFile());
        reader.openFile();
        Map<String, String> mappings = new LinkedHashMap<>();
        try {
            List<Object[]> rows = reader.getAllRow();
            if (rows != null && rows.size() > 1) {
                List<Object[]> dataRows = rows.subList(1, rows.size()).stream()
                        .filter(Objects::nonNull).collect(Collectors.toList());
                // 保留逐行对应关系，避免把多个旧机构合成一个待查文本。
                List<OrgData> orgs = CJExcelUtil.initImportExcelDatas(OrgData.titleMap, dataRows, OrgData.class);
                for (OrgData org : orgs) {
                    addMapping(mappings, org.getOldOrgId(), org.getNewOrgId());
                    addMapping(mappings, org.getOldOrgName(), org.getNewOrgName());
                }
            }
        } finally {
            reader.closeFile();
        }
        if (mappings.entrySet().stream().allMatch(entry -> entry.getKey().equals(entry.getValue()))) {
            throw new IllegalArgumentException("Excel 没有发生变化的机构编码或名称：" + excelPath);
        }
        return mappings;
    }

    private static void addMapping(Map<String, String> mappings, String oldValue, String newValue) {
        if (oldValue == null || newValue == null || oldValue.trim().isEmpty() || newValue.trim().isEmpty()) {
            return;
        }
        String oldText = oldValue.trim();
        String newText = newValue.trim();
        if (!mappings.containsKey(oldText)) {
            mappings.put(oldText, newText);
        } else if (mappings.get(oldText) != null && !newText.equals(mappings.get(oldText))) {
            mappings.put(oldText, null);
            log.warn("旧机构值有多个目标，命中的配置字段需人工处理，旧值={}", oldText);
        }
    }

    private static String mappingPattern(String oldValue) {
        String literal = Pattern.quote(oldValue);
        // 避免替换更长数字或标识符中的一段机构编码。
        return oldValue.matches("[0-9]+") ? "(?<![A-Za-z0-9_])" + literal + "(?![A-Za-z0-9_])" : literal;
    }

    private static void checkTable(Connection connection, ConfigTable table, Map<String, String> mappings,
                                   Pattern pattern, List<String> updates) throws SQLException {
        String keys = "`query_id`, `version`" + (table.orderKey == null ? "" : ", " + identifier(table.orderKey));
        String qualifiedTable = "`query`." + identifier(table.name);
        String sql = "SELECT " + keys + ", " + Arrays.stream(table.columns)
                .map(CheckQueryConfigSql::identifier).collect(Collectors.joining(", "))
                + " FROM " + qualifiedTable + " ORDER BY " + keys;
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(60);
            try (ResultSet rows = statement.executeQuery(sql)) {
                while (rows.next()) {
                    String keyCondition = "`query_id` = " + literal(rows.getString("query_id"))
                            + " AND `version` = " + literal(rows.getString("version"));
                    if (table.orderKey != null) {
                        keyCondition += " AND " + identifier(table.orderKey) + " = " + rows.getInt(table.orderKey);
                    }
                    for (String column : table.columns) {
                        String original = rows.getString(column);
                        if (original == null || original.isEmpty()) {
                            continue;
                        }
                        Matcher matcher = pattern.matcher(original);
                        StringBuffer revised = new StringBuffer();
                        boolean ambiguous = false;
                        // 单次扫描原值，避免把本次替换出的新机构再次替换。
                        while (matcher.find()) {
                            String replacement = mappings.get(matcher.group());
                            if (replacement == null) {
                                ambiguous = true;
                                break;
                            }
                            matcher.appendReplacement(revised, Matcher.quoteReplacement(replacement));
                        }
                        if (ambiguous) {
                            log.warn("跳过有歧义的 Query 配置字段，表={}，定位条件={}，字段={}，旧值={}",
                                    table.name, keyCondition, column, matcher.group());
                            continue;
                        }
                        String updated = matcher.appendTail(revised).toString();
                        if (!original.equals(updated)) {
                            String field = identifier(column);
                            updates.add("UPDATE " + qualifiedTable + " SET " + field + " = " + literal(updated)
                                    + " WHERE " + keyCondition + " AND CAST(CONVERT(" + field
                                    + " USING utf8mb4) AS BINARY) = CAST(" + literal(original) + " AS BINARY);");
                        }
                    }
                }
            }
        }
    }

    private static String identifier(String value) {
        return "`" + value + "`";
    }

    private static String literal(String value) {
        if (value.indexOf('\\') < 0 && value.chars().noneMatch(Character::isISOControl)) {
            return "_utf8mb4'" + value.replace("'", "''") + "'";
        }
        // 多行 SQL、脚本和反斜杠用十六进制表示，避免受 MySQL 转义模式影响。
        StringBuilder hex = new StringBuilder();
        for (byte item : value.getBytes(StandardCharsets.UTF_8)) {
            hex.append(Character.forDigit((item & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(item & 0x0f, 16));
        }
        return "CONVERT(X'" + hex + "' USING utf8mb4)";
    }

    private static String requiredEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("缺少环境变量 " + key);
        }
        return value;
    }

    private static final class ConfigTable {
        private final String name;
        private final String orderKey;
        private final String[] columns;

        private ConfigTable(String name, String orderKey, String... columns) {
            this.name = name;
            this.orderKey = orderKey;
            this.columns = columns;
        }
    }
}
