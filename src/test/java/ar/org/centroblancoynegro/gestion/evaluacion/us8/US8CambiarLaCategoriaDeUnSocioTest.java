package ar.org.centroblancoynegro.gestion.evaluacion.us8;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-8 · Cambiar la categoría de un socio.
 *
 * Son de caja negra: categorías, socios y cargos se cargan con SQL directo, el
 * cambio se pide por HTTP y después se mira la base para confirmar qué quedó
 * guardado.
 *
 * Datos base: las categorías Infantil (6 a 11), Cadete (12 a 17), Juvenil
 * (13 a 20), Activo (18 o más) y Vitalicio (sin límite de edad); el socio
 * Rodrigo Sosa (N° 1078), de 15 años, Cadete, con la reclasificación
 * automática activada; la socia Lucía Pereyra (N° 1079), de 34 años, Activo,
 * también con la reclasificación activada.
 *
 * Que el selector ofrezca solo categorías activas, que no se pueda guardar sin
 * cambios, que el check se desmarque solo en la pantalla y que la acción no
 * se ofrezca a otros roles van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-8 · Cambiar la categoría de un socio")
class US8CambiarLaCategoriaDeUnSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String BLOCK = "ck_us8_falla";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long infantil;

    long cadete;

    long juvenil;

    long activo;

    long vitalicio;

    long sosa;

    long pereyra;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, historial, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, member_category_changes, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        infantil = category("Infantil", 6, 11, true);
        cadete = category("Cadete", 12, 17, true);
        juvenil = category("Juvenil", 13, 20, true);
        activo = category("Activo", 18, null, true);
        vitalicio = category("Vitalicio", null, null, true);
        nextMemberNumber = 1078;
        sosa = member("Rodrigo", "Sosa", today.minusYears(15).minusDays(10), cadete, false, "ACTIVE");
        pereyra = member("Lucía", "Pereyra", today.minusYears(34).minusDays(10), activo, false, "ACTIVE");
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE member_category_changes DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Cambio y registro
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cambio válido: el socio queda con la categoría nueva, y la respuesta es la ficha con ella")
    void cambioValido() {
        HttpResponse<String> response = change(staff, pereyra, vitalicio, "Cumplió 30 años como socia", true);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(pereyra);
        assertThat(((Number) JsonPath.read(response.body(), "$.category.id")).longValue()).isEqualTo(vitalicio);
        assertThat((String) JsonPath.read(response.body(), "$.category.name")).isEqualTo("Vitalicio");
        assertThat((Boolean) JsonPath.read(response.body(), "$.autoReclassify")).isTrue();
        assertThat(categoryOf(pereyra)).isEqualTo(vitalicio);
        assertThat(overridden(pereyra)).isFalse();
    }

    @Test
    @DisplayName("Motivo obligatorio: sin motivo, vacío, en blanco o de más de 200 caracteres responde VALIDATION_ERROR en reason y no cambia nada")
    void motivoObligatorio() {
        for (String reason : new String[] {null, "", "   ", "a".repeat(201)}) {
            HttpResponse<String> response = change(staff, pereyra, vitalicio, reason, true);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(String.valueOf(reason)).contains("reason");
        }
        assertThat(categoryOf(pereyra)).isEqualTo(activo);
        assertThat(changes(pereyra)).isEmpty();

        HttpResponse<String> longest = change(staff, pereyra, vitalicio, "a".repeat(200), true);
        assertThat(longest.statusCode()).as(longest.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("Registro del cambio: queda una entrada con la categoría nueva, el motivo, el momento y quién lo hizo")
    void registroDelCambio() {
        Instant before = Instant.now().minusSeconds(5);

        HttpResponse<String> response = change(staff, sosa, juvenil, "Pasa al plantel juvenil", true);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> rows = changes(sosa);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(((Number) row.get("member_category_id")).longValue()).isEqualTo(juvenil);
        assertThat(row.get("reason")).isEqualTo("Pasa al plantel juvenil");
        assertThat(((Number) row.get("changed_by_user_id")).longValue()).isEqualTo(staffUser);
        Instant at = ((Timestamp) row.get("created_at")).toInstant();
        assertThat(Duration.between(before, at).toSeconds()).isBetween(0L, 120L);
    }

    @Test
    @DisplayName("Categoría desactivada mientras cargo: responde CATEGORY_INACTIVE y no cambia nada ni registra el cambio")
    void categoriaDesactivada() {
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", vitalicio);

        HttpResponse<String> response = change(staff, pereyra, vitalicio, "Cumplió 30 años como socia", true);

        Errors.verify(response, 409, "CATEGORY_INACTIVE");
        assertThat(categoryOf(pereyra)).isEqualTo(activo);
        assertThat(changes(pereyra)).isEmpty();
    }

    @Test
    @DisplayName("Socio inactivo: a un socio dado de baja también se le puede cambiar la categoría")
    void socioInactivo() {
        long ruiz = member("Carlos", "Ruiz", today.minusYears(60), activo, false, "INACTIVE");

        HttpResponse<String> response = change(staff, ruiz, vitalicio, "Corrección de la comisión", true);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(categoryOf(ruiz)).isEqualTo(vitalicio);
        assertThat(changes(ruiz)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status::text FROM members WHERE id = ?", String.class, ruiz))
                .isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("Los cargos ya emitidos no cambian: la cuota ya generada conserva su concepto, importe, descripción y cuenta")
    void losCargosYaEmitidosNoCambian() {
        long charge = membershipCharge(pereyra, activo, "Cuota societaria - Activo - Diciembre 2026", "15000.00");
        Map<String, Object> before = chargeRow(charge);

        HttpResponse<String> response = change(staff, pereyra, vitalicio, "Cumplió 30 años como socia", true);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(chargeRow(charge)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Reclasificación automática
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Se desmarca solo: una categoría que no corresponde a su edad se guarda con la reclasificación desactivada")
    void seDesmarcaSolo() {
        HttpResponse<String> response = change(staff, sosa, activo, "Juega en primera, decisión de la comisión", false);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(categoryOf(sosa)).isEqualTo(activo);
        assertThat(overridden(sosa)).isTrue();
        assertThat((Boolean) JsonPath.read(response.body(), "$.autoReclassify")).isFalse();
    }

    @Test
    @DisplayName("No se desmarca si coincide: con una categoría que incluye su edad, el check queda como se pidió")
    void noSeDesmarcaSiCoincide() {
        long other = member("Tomás", "Gómez", today.minusYears(15).minusDays(10), cadete, true, "ACTIVE");

        HttpResponse<String> kept = change(staff, sosa, juvenil, "Pasa al plantel juvenil", true);
        HttpResponse<String> unmarked = change(staff, other, juvenil, "Pasa al plantel juvenil", false);

        assertThat(kept.statusCode()).as(kept.body()).isEqualTo(200);
        assertThat(overridden(sosa)).isFalse();
        assertThat(unmarked.statusCode()).as(unmarked.body()).isEqualTo(200);
        assertThat(overridden(other)).isTrue();
    }

    @Test
    @DisplayName("No se puede marcar si no corresponde: con una categoría nueva fuera de su edad responde CATEGORY_AGE_MISMATCH con la edad y el rango")
    void noSePuedeMarcarConLaNueva() {
        HttpResponse<String> response = change(staff, sosa, activo, "Juega en primera, decisión de la comisión", true);

        Errors.verify(response, 409, "CATEGORY_AGE_MISMATCH");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.age")).intValue()).isEqualTo(15);
        assertThat(((Number) JsonPath.read(response.body(), "$.details.minAge")).intValue()).isEqualTo(18);
        Object maxAge = JsonPath.read(response.body(), "$.details.maxAge");
        assertThat(maxAge).isNull();
        assertThat(categoryOf(sosa)).isEqualTo(cadete);
        assertThat(overridden(sosa)).isFalse();
        assertThat(changes(sosa)).isEmpty();
    }

    @Test
    @DisplayName("No se puede marcar si no corresponde: con la categoría actual fuera de su edad, marcar solo el check también se rechaza")
    void noSePuedeMarcarConLaActual() {
        long other = member("Tomás", "Gómez", today.minusYears(15).minusDays(10), activo, true, "ACTIVE");

        HttpResponse<String> response = change(staff, other, activo, null, true);

        Errors.verify(response, 409, "CATEGORY_AGE_MISMATCH");
        assertThat(overridden(other)).isTrue();
    }

    @Test
    @DisplayName("Se puede cambiar sin cambiar la categoría: marcar o desmarcar el check se guarda sin motivo y sin registrar un cambio")
    void soloElCheck() {
        HttpResponse<String> unmark = change(staff, pereyra, activo, null, false);

        assertThat(unmark.statusCode()).as(unmark.body()).isEqualTo(200);
        assertThat(overridden(pereyra)).isTrue();
        assertThat((Boolean) JsonPath.read(unmark.body(), "$.autoReclassify")).isFalse();

        HttpResponse<String> mark = change(staff, pereyra, activo, null, true);

        assertThat(mark.statusCode()).as(mark.body()).isEqualTo(200);
        assertThat(overridden(pereyra)).isFalse();
        assertThat(categoryOf(pereyra)).isEqualTo(activo);
        assertThat(changes(pereyra)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Otros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Atomicidad: si falla la escritura del historial, la categoría y el check no cambian")
    void atomicidad() {
        jdbc.execute("ALTER TABLE member_category_changes ADD CONSTRAINT " + BLOCK + " CHECK (false) NOT VALID");

        HttpResponse<String> response = change(staff, sosa, activo, "Juega en primera, decisión de la comisión", false);

        assertThat(response.statusCode()).as(response.body()).isNotEqualTo(200);
        assertThat(categoryOf(sosa)).isEqualTo(cadete);
        assertThat(overridden(sosa)).isFalse();
    }

    @Test
    @DisplayName("Solo secretaría y administrador: el contador recibe FORBIDDEN y nada cambia; el administrador sí puede")
    void soloSecretariaYAdministrador() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(change(loggedIn("contador@gmail.com"), pereyra, vitalicio, "Cumplió 30 años", true),
                403, "FORBIDDEN");
        assertThat(categoryOf(pereyra)).isEqualTo(activo);

        HttpResponse<String> admin = change(loggedIn("admin@gmail.com"), pereyra, vitalicio, "Cumplió 30 años", true);
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(categoryOf(pereyra)).isEqualTo(vitalicio);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("La ficha trae autoReclassify: true con la reclasificación activada, false con la categoría fijada a mano")
    void autoReclassifyEnLaFicha() {
        long other = member("Tomás", "Gómez", today.minusYears(15).minusDays(10), activo, true, "ACTIVE");

        HttpResponse<String> marked = staff.get("/api/members/" + sosa);
        HttpResponse<String> fixed = staff.get("/api/members/" + other);

        assertThat(marked.statusCode()).as(marked.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(marked.body(), "$.autoReclassify")).isTrue();
        assertThat((Boolean) JsonPath.read(fixed.body(), "$.autoReclassify")).isFalse();
    }

    @Test
    @DisplayName("Categoría inexistente: responde VALIDATION_ERROR en categoryId")
    void categoriaInexistente() {
        HttpResponse<String> response = change(staff, pereyra, 9999, "Corrección", true);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("categoryId");
        assertThat(categoryOf(pereyra)).isEqualTo(activo);
    }

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(change(staff, 9999, vitalicio, "Corrección", true), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cambia nada")
    void sinSesion() {
        Errors.verify(change(new Client(port), pereyra, vitalicio, "Corrección", true), 401, "UNAUTHENTICATED");
        assertThat(categoryOf(pereyra)).isEqualTo(activo);
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static HttpResponse<String> change(Client client, long member, long category, String reason,
                                               boolean autoReclassify) {
        return client.put("/api/members/" + member + "/category", "{\"categoryId\": " + category
                + ", \"reason\": " + json(reason) + ", \"autoReclassify\": " + autoReclassify + "}");
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private long categoryOf(long member) {
        return jdbc.queryForObject("SELECT member_category_id FROM members WHERE id = ?", Long.class, member);
    }

    private boolean overridden(long member) {
        return jdbc.queryForObject("SELECT category_overridden FROM members WHERE id = ?", Boolean.class, member);
    }

    private List<Map<String, Object>> changes(long member) {
        return jdbc.queryForList("SELECT member_category_id, reason, changed_by_user_id, created_at "
                + "FROM member_category_changes WHERE member_id = ? ORDER BY id", member);
    }

    private Map<String, Object> chargeRow(long charge) {
        return jdbc.queryForMap("SELECT concept_id, description, amount, income_account_id, status::text AS status "
                + "FROM charges WHERE id = ?", charge);
    }

    private long category(String name, Integer minAge, Integer maxAge, boolean active) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, min_age, max_age, is_active) "
                + "VALUES (?, ?, ?, ?) RETURNING id", Long.class, name, minAge, maxAge, active);
    }

    private long member(String firstName, String lastName, LocalDate birthDate, long category, boolean overridden,
                        String status) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, firstName, lastName, Date.valueOf(birthDate));
        LocalDate leftOn = null;
        if ("INACTIVE".equals(status)) {
            leftOn = today.minusDays(40);
        }
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, "
                + "category_overridden, status, joined_on, left_on) VALUES (?, ?, ?, ?, CAST(? AS member_status), "
                + "DATE '2015-03-12', ?) RETURNING id", Long.class, person, nextMemberNumber++, category, overridden,
                status, leftOn == null ? null : Date.valueOf(leftOn));
    }

    /** Una cuota societaria pendiente del mes en curso, ya emitida. */
    private long membershipCharge(long member, long category, String description, String amount) {
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id",
                Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, "
                + "is_default) VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, today.getYear(), today.getMonthValue(),
                Date.valueOf(today.withDayOfMonth(10)));
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'MEMBERSHIP', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period, member,
                person, concept, description, new BigDecimal(amount), account);
    }
}
