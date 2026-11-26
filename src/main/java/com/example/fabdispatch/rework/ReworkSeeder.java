package com.example.fabdispatch.rework;

import com.example.fabdispatch.auth.AuthService;
import com.example.fabdispatch.common.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * 厚度返工特性的幂等种子数据：
 * 工艺工程师账号、3/5 两档返工配方、返工资源，以及从厚度 108 开始的演示批次。
 * 独立于主 DataSeeder 的“已有用户即跳过”，保证老库升级也能补齐工程师账号。
 */
@Component
@Order(100)
public class ReworkSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(ReworkSeeder.class);

    private final JdbcTemplate jdbc;
    private final AuthService authService;
    private final Ids ids;

    public ReworkSeeder(JdbcTemplate jdbc, AuthService authService, Ids ids) {
        this.jdbc = jdbc;
        this.authService = authService;
        this.ids = ids;
    }

    @Override
    public void run(String... args) {
        ensureEngineer();
        seedRecipesAndResources();
        seedDemoLot();
    }

    private void ensureEngineer() {
        Long cnt = jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='engineer'", Long.class);
        if (cnt != null && cnt > 0) {
            return;
        }
        jdbc.update("INSERT INTO app_user(username, password_hash, display_name, role, actor_no) " +
                        "VALUES ('engineer', ?, '范工艺', 'ENGINEER', 'ACT-ENG')",
                authService.encode("engineer123"));
        log.info("已补齐工艺工程师账号 engineer/engineer123 (ENGINEER)");
    }

    private void seedRecipesAndResources() {
        jdbc.update("INSERT INTO rework_recipe(code, name, remove_units) VALUES " +
                "('THK_R3','薄化/抛光返工配方(去除3)',3) ON CONFLICT (code) DO NOTHING");
        jdbc.update("INSERT INTO rework_recipe(code, name, remove_units) VALUES " +
                "('THK_R5','薄化/抛光返工配方(去除5)',5) ON CONFLICT (code) DO NOTHING");
        jdbc.update("INSERT INTO rework_resource(resource_no, name) VALUES " +
                "('RW-TOOL-01','1号厚度减薄/抛光机台') ON CONFLICT (resource_no) DO NOTHING");
        jdbc.update("INSERT INTO rework_resource(resource_no, name) VALUES " +
                "('RW-TOOL-02','2号厚度减薄/抛光机台') ON CONFLICT (resource_no) DO NOTHING");
    }

    private void seedDemoLot() {
        Long exists = jdbc.queryForObject("SELECT count(*) FROM lot WHERE lot_no='LOT-RW-108'", Long.class);
        if (exists != null && exists > 0) {
            return;
        }
        Long routeId = jdbc.queryForObject(
                "INSERT INTO route(route_no, product_code, name) VALUES " +
                        "('RT-RW-THK','P-THK','厚度返工演示路线(成型->光刻->刻蚀)') " +
                        "ON CONFLICT (route_no) DO UPDATE SET route_no=EXCLUDED.route_no RETURNING id",
                Long.class);
        // 上面 ON CONFLICT ... RETURNING 在冲突时也能取回 id；若驱动返回异常则回退查询。
        if (routeId == null) {
            routeId = jdbc.queryForObject("SELECT id FROM route WHERE route_no='RT-RW-THK'", Long.class);
        }
        step(routeId, 10, "THK-FORM", "厚度成型/量测", "DEP25");
        step(routeId, 20, "PHOTO", "光刻", null);
        step(routeId, 30, "ETCH", "刻蚀", null);

        Long orderId = jdbc.queryForObject(
                "INSERT INTO production_order(order_no, product_code, product_name, total_wafers) " +
                        "VALUES ('MO-RW-THK','P-THK','厚度超规有限返工演示订单',25) " +
                        "ON CONFLICT (order_no) DO UPDATE SET order_no=EXCLUDED.order_no RETURNING id",
                Long.class);
        if (orderId == null) {
            orderId = jdbc.queryForObject("SELECT id FROM production_order WHERE order_no='MO-RW-THK'", Long.class);
        }

        OffsetDateTime ready = OffsetDateTime.parse("2026-11-27T09:30:00+08:00");
        Long lotId = jdbc.queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes, dispatch_status, " +
                        "initial_thickness, latest_thickness) " +
                        "VALUES ('LOT-RW-108',?,?,25,10,?,240,'READY',108,108) RETURNING id",
                Long.class, orderId, routeId, ready);
        jdbc.update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, step_name, " +
                        "rework, status) VALUES (?,?,1,10,'THK-FORM','厚度成型/量测',FALSE,'ENTERED')",
                ids.next("HIS"), lotId);
        log.info("已写入厚度返工演示批次 LOT-RW-108（初始厚度 108，当前 seq=10，后继 seq=20）");
    }

    private void step(long routeId, int seq, String code, String name, String recipe) {
        Integer cnt = jdbc.queryForObject(
                "SELECT count(*) FROM route_step WHERE route_id=? AND seq=?", Integer.class, routeId, seq);
        if (cnt != null && cnt > 0) {
            return;
        }
        jdbc.update("INSERT INTO route_step(route_id, seq, step_code, step_name, required_recipe_code, " +
                        "wait_limit_minutes) VALUES (?,?,?,?,?,240)",
                routeId, seq, code, name, recipe);
    }
}
