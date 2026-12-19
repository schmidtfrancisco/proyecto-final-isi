package ar.org.centroblancoynegro.gestion.evaluacion.us46;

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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-46 · Anular un cargo.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * anulación miran la base para confirmar qué quedó guardado.
 * Qué muestra el modal y que la acción no se ofrezca son de la pantalla y
 * van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-46 · Anular un cargo")
class US46AnularCargoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long account;

    long category;

    long membershipConcept;

    /** Período de noviembre de 2026. */
    long november;

    long member;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, pagos, débitos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo mayor', true, ?) RETURNING id", Long.class, account);
        membershipConcept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, "
                + "is_default) VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 8500, DATE '2025-01-01')",
                membershipConcept);
        november = period(11);
        nextMemberNumber = 4600;
        member = createMember("Juana", "Peralta");
    }

    // ------------------------------------------------------------------
    //  Anular
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Anulación válida: queda anulado con la fecha de hoy y el motivo, y deja de figurar entre los pendientes")
    void anulacionValida() {
        long charge = membershipCharge(member, november);

        HttpResponse<String> response = staff.post(cancelUrl(charge), request("Se emitió dos veces"));

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.id")).longValue()).isEqualTo(charge);
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(body, "$.cancelledOn")).isEqualTo(today.toString());
        assertThat((String) JsonPath.read(body, "$.cancelledReason")).isEqualTo("Se emitió dos veces");
        Map<String, Object> row = chargeRow(charge);
        assertThat(row.get("status")).isEqualTo("CANCELLED");
        assertThat(row.get("cancelled_on").toString()).isEqualTo(today.toString());
        assertThat(row.get("cancelled_reason")).isEqualTo("Se emitió dos veces");
        assertThat((List<Integer>) JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items[*].id"))
                .doesNotContain((int) charge);
    }

    @Test
    @DisplayName("Anulación válida: también un cargo esporádico pendiente")
    void anularUnEsporadico() {
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'SEG', 'Seguro deportivo', ?) RETURNING id", Long.class, account);
        long charge = charge(member, november, "OTHER", null, concept, "Seguro deportivo - Noviembre 2026");

        assertThat(staff.post(cancelUrl(charge), request("El club decidió no cobrarlo")).statusCode()).isEqualTo(200);
        assertThat(chargeRow(charge).get("status")).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Motivo obligatorio: sin motivo, vacío o con solo espacios responde VALIDATION_ERROR y el cargo no cambia")
    void motivoObligatorio() {
        long charge = membershipCharge(member, november);

        for (String body : List.of("{}", request(""), request("   "))) {
            HttpResponse<String> response = staff.post(cancelUrl(charge), body);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(body).contains("reason");
        }
        Map<String, Object> row = chargeRow(charge);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("cancelled_on")).isNull();
    }

    @Test
    @DisplayName("Cargo ya anulado: anularlo otra vez responde CHARGE_NOT_PENDING y conserva su fecha y motivo")
    void cargoYaAnulado() {
        long charge = membershipCharge(member, november);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = DATE '2026-11-20', "
                + "cancelled_reason = 'Error de emisión' WHERE id = ?", charge);

        HttpResponse<String> response = staff.post(cancelUrl(charge), request("Otra vez"));

        Errors.verify(response, 409, "CHARGE_NOT_PENDING");
        assertThat((String) JsonPath.read(response.body(), "$.details.status")).isEqualTo("CANCELLED");
        Map<String, Object> row = chargeRow(charge);
        assertThat(row.get("cancelled_on").toString()).isEqualTo("2026-11-20");
        assertThat(row.get("cancelled_reason")).isEqualTo("Error de emisión");
    }

    @Test
    @DisplayName("Cargo pagado: anular un cargo cobrado responde CHARGE_NOT_PENDING y sigue pagado con su pago")
    void cargoPagado() {
        long charge = membershipCharge(member, november);
        long payment = payment();
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id = ?", payment, charge);

        HttpResponse<String> response = staff.post(cancelUrl(charge), request("Error"));

        Errors.verify(response, 409, "CHARGE_NOT_PENDING");
        assertThat((String) JsonPath.read(response.body(), "$.details.status")).isEqualTo("PAID");
        Map<String, Object> row = chargeRow(charge);
        assertThat(row.get("status")).isEqualTo("PAID");
        assertThat(((Number) row.get("payment_id")).longValue()).isEqualTo(payment);
        assertThat(row.get("cancelled_on")).isNull();
    }

    @Test
    @DisplayName("Cargo en débito presentado: con el ítem sin respuesta responde CHARGE_IN_DEBIT y sigue pendiente")
    void cargoEnDebitoPresentado() {
        long charge = membershipCharge(member, november);
        debit(charge, november, "PRESENTED", "PENDING");

        Errors.verify(staff.post(cancelUrl(charge), request("Error")), 409, "CHARGE_IN_DEBIT");

        assertThat(chargeRow(charge).get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Cargo en débito presentado: un lote ya procesado con el ítem rechazado, o en borrador, no bloquea")
    void loteProcesadoOBorradorNoBloquea() {
        long october = period(10);
        long rejected = membershipCharge(member, october);
        long draft = membershipCharge(member, november);
        debit(rejected, october, "PROCESSED", "REJECTED");
        debit(draft, november, "DRAFT", "PENDING");

        assertThat(staff.post(cancelUrl(rejected), request("Error")).statusCode()).isEqualTo(200);
        assertThat(staff.post(cancelUrl(draft), request("Error")).statusCode()).isEqualTo(200);
        assertThat(chargeRow(rejected).get("status")).isEqualTo("CANCELLED");
        assertThat(chargeRow(draft).get("status")).isEqualTo("CANCELLED");
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Los otros cargos del socio: anulada una actividad, la cuota y la otra actividad del mes siguen pendientes")
    void losOtrosCargosDelSocio() {
        long natacion = createDiscipline("Natación");
        long voley = createDiscipline("Vóley");
        long swim = createGroup(natacion, "Pre-competitivo");
        long volley = createGroup(voley, "Sub-14");
        long membership = membershipCharge(member, november);
        long first = charge(member, november, "ACTIVITY", enroll(member, swim), activityConcept(swim),
                "Natación · Pre-competitivo - Noviembre 2026");
        long second = charge(member, november, "ACTIVITY", enroll(member, volley), activityConcept(volley),
                "Vóley · Sub-14 - Noviembre 2026");

        assertThat(staff.post(cancelUrl(first), request("Error")).statusCode()).isEqualTo(200);

        assertThat(chargeRow(first).get("status")).isEqualTo("CANCELLED");
        assertThat(chargeRow(membership).get("status")).isEqualTo("PENDING");
        assertThat(chargeRow(second).get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("El período no cambia: un período generado sigue generado, con su fecha de generación")
    void elPeriodoNoCambia() {
        jdbc.update("UPDATE billing_periods SET status = 'GENERATED', generated_at = TIMESTAMPTZ '2026-11-01 10:00:00-03' "
                + "WHERE id = ?", november);
        long charge = membershipCharge(member, november);

        assertThat(staff.post(cancelUrl(charge), request("Error")).statusCode()).isEqualTo(200);

        Map<String, Object> period = jdbc.queryForMap(
                "SELECT status::text AS status, generated_at FROM billing_periods WHERE id = ?", november);
        assertThat(period.get("status")).isEqualTo("GENERATED");
        assertThat(period.get("generated_at")).isNotNull();
    }

    @Test
    @DisplayName("El concepto no cambia: el concepto sigue activo y con su precio")
    void elConceptoNoCambia() {
        long charge = membershipCharge(member, november);

        assertThat(staff.post(cancelUrl(charge), request("Error")).statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT is_active FROM billable_concepts WHERE id = ?", Boolean.class,
                membershipConcept)).isTrue();
        List<Map<String, Object>> prices = jdbc.queryForList(
                "SELECT amount FROM concept_prices WHERE concept_id = ?", membershipConcept);
        assertThat(prices).hasSize(1);
        assertThat(new BigDecimal(prices.get(0).get("amount").toString())).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Sin movimiento de dinero: no se registra ningún pago y el importe del cargo no cambia")
    void sinMovimientoDeDinero() {
        long charge = membershipCharge(member, november);

        assertThat(staff.post(cancelUrl(charge), request("Error")).statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class)).isZero();
        Map<String, Object> row = chargeRow(charge);
        assertThat(row.get("payment_id")).isNull();
        assertThat(new BigDecimal(row.get("amount").toString())).isEqualByComparingTo("8500");
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede anular, el administrador sí")
    void soloSecretariaYAdministrador() {
        long charge = membershipCharge(member, november);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").post(cancelUrl(charge), request("Error")), 403, "FORBIDDEN");
        assertThat(chargeRow(charge).get("status")).isEqualTo("PENDING");
        assertThat(loggedIn("admin@gmail.com").post(cancelUrl(charge), request("Error")).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Cargo inexistente: responde 404 CHARGE_NOT_FOUND")
    void cargoInexistente() {
        Errors.verify(staff.post(cancelUrl(9999), request("Error")), 404, "CHARGE_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y el cargo sigue pendiente")
    void sinSesion() {
        long charge = membershipCharge(member, november);

        Errors.verify(new Client(port).post(cancelUrl(charge), request("Error")), 401, "UNAUTHENTICATED");
        assertThat(chargeRow(charge).get("status")).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String cancelUrl(long chargeId) {
        return "/api/charges/" + chargeId + "/cancel";
    }

    private static String pendingUrl(long memberId) {
        return "/api/members/" + memberId + "/charges/pending";
    }

    private static String request(String reason) {
        return "{\"reason\": \"" + reason + "\"}";
    }

    private Map<String, Object> chargeRow(long id) {
        return jdbc.queryForMap("SELECT c.*, c.status::text AS status FROM charges c WHERE id = ?", id);
    }

    private long period(int month) {
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (2026, ?, ?) RETURNING id",
                Long.class, month, Date.valueOf(LocalDate.of(2026, month, 10)));
    }

    private long createMember(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private long createDiscipline(String name) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', true) "
                        + "RETURNING id", Long.class, name);
    }

    private long createGroup(long disciplineId, String name) {
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                + "VALUES (?, ?, true, ?) RETURNING id", Long.class, disciplineId, name, account);
    }

    private long activityConcept(long groupId) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, groupId);
    }

    private long enroll(long memberId, long groupId) {
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on) "
                + "VALUES (?, ?, DATE '2026-03-01') RETURNING id", Long.class, memberId, groupId);
    }

    private long membershipCharge(long memberId, long periodId) {
        return charge(memberId, periodId, "MEMBERSHIP", null, membershipConcept, "Cuota societaria - Noviembre 2026");
    }

    private long charge(long memberId, long periodId, String type, Long enrollmentId, long conceptId, String description) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, ?::charge_type, ?, ?, ?, 8500, ?, 'PENDING') RETURNING id",
                Long.class, periodId, memberId, person, type, enrollmentId, conceptId, description, account);
    }

    private long payment() {
        long asset = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET', true, true) RETURNING id", Long.class);
        long box = jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                + "VALUES ('CAJA', 'Caja', 'CASH', ?) RETURNING id", Long.class, asset);
        long method = paymentMethod();
        return jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES ('S-000001', ?, ?, DATE '2026-11-15', 8500) RETURNING id",
                Long.class, method, box);
    }

    private long paymentMethod() {
        List<Long> existing = jdbc.queryForList("SELECT id FROM payment_methods WHERE code = 'CASH'", Long.class);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);
    }

    /** Pone el cargo en un lote de débito del período, con el estado del lote y el resultado del ítem. */
    private void debit(long chargeId, long periodId, String batchStatus, String result) {
        long person = jdbc.queryForObject("SELECT billed_to_person_id FROM charges WHERE id = ?", Long.class, chargeId);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, ?, DATE '2025-01-01') RETURNING id", Long.class, person,
                paymentMethod(), "011000000000000000" + String.format("%04d", chargeId));
        long batch = jdbc.queryForObject("INSERT INTO debit_batches (billing_period_id, status, presented_on, "
                + "processed_on) VALUES (?, ?::debit_batch_status, ?, ?) RETURNING id", Long.class, periodId, batchStatus,
                "DRAFT".equals(batchStatus) ? null : Date.valueOf(LocalDate.of(2026, 11, 5)),
                "PROCESSED".equals(batchStatus) ? Date.valueOf(LocalDate.of(2026, 11, 20)) : null);
        long item = jdbc.queryForObject("INSERT INTO debit_batch_items (debit_batch_id, debit_mandate_id, reference, "
                + "amount, result, rejection_reason) VALUES (?, ?, ?, 8500, ?::debit_item_result, ?) RETURNING id",
                Long.class, batch, mandate, "REF-" + chargeId, result,
                "REJECTED".equals(result) ? "Fondos insuficientes" : null);
        jdbc.update("INSERT INTO debit_batch_item_charges (debit_batch_item_id, charge_id) VALUES (?, ?)", item, chargeId);
    }
}
