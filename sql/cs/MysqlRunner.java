import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 执行一个 .sql 文件（MySQL），给没有 mysql 客户端的机器用。
 *
 * 用法：
 *   java -cp <mysql-connector-j.jar> MysqlRunner.java <host> <port> <user> <password> <sqlFile>
 *
 * 说明：连接串打开 allowMultiQueries，整个文件一次 send 给服务端，
 * 由服务端自己按分号切分——比在客户端用正则切安全（SQL 里的字符串可能含分号，
 * 比如 penalty_note 里的 '按剩余月数 ×20 元计' 这类文案）。
 * 输出只用 ASCII，避免控制台编码不同导致乱码。
 */
public class MysqlRunner {
    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.out.println("usage: MysqlRunner <host> <port> <user> <password> <sqlFile>");
            System.exit(2);
        }
        String host = args[0];
        String port = args[1];
        String user = args[2];
        String pass = args[3];
        Path file = Path.of(args[4]);

        String sql = read(file);
        String url = "jdbc:mysql://" + host + ":" + port + "/?useSSL=false"
                + "&allowPublicKeyRetrieval=true&allowMultiQueries=true"
                + "&serverTimezone=Asia/Shanghai&characterEncoding=UTF-8"
                + "&connectTimeout=5000&socketTimeout=30000";

        try (Connection c = DriverManager.getConnection(url, user, pass);
             Statement st = c.createStatement()) {
            boolean hasResult = st.execute(sql);
            int updated = 0;
            while (true) {
                if (!hasResult) {
                    updated += Math.max(st.getUpdateCount(), 0);
                }
                if (st.getMoreResults() == false && st.getUpdateCount() == -1) {
                    break;
                }
                hasResult = false;
            }
            System.out.println("OK  " + file.getFileName() + "  rowsAffected~" + updated);
        }
    }

    private static String read(Path p) throws IOException {
        String s = Files.readString(p, StandardCharsets.UTF_8);
        if (s.startsWith("\uFEFF")) {
            s = s.substring(1);
        }
        return s;
    }
}