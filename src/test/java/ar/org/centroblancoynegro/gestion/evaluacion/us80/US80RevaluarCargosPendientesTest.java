package ar.org.centroblancoynegro.gestion.evaluacion.us80;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-80 · Revaluar los cargos pendientes de un concepto.
 *
 * Son de caja negra: conceptos, precios, socios, cargos, cobros y lotes de
 * débito se cargan con SQL directo; la previa y la revaluación se piden por
 * HTTP y después se mira la base.
 *
 * Datos base: la cuota societaria de la categoría Activo, con precio $15.000
 * desde 2025 y $18.000 desde hoy; la de la categoría Cadete, $9.000. Cargos de
 * la cuota Activo, en octubre, noviembre y diciembre de 2026:
 *   Juana Peralta (N° 8001): los tres meses, pendientes, a $15.000.
 *   Pedro Gómez (N° 8002): diciembre, pendiente, a $15.000.
 *   Lucía Sosa (N° 8003): diciembre, PAGADO, a $15.000.
 *   Carlos Ruiz (N° 8004): noviembre, ANULADO, a $15.000.
 *   Tomás Díaz (N° 8005, Cadete): diciembre, pendiente, $9.000 de la cuota Cadete.
 *
 * El aviso en el modal de precios, la confirmación y que la acción no se
 * ofrezca a otros roles van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-80 · Revaluar los cargos pendientes de un concepto")
class US80RevaluarCargosPendientesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String BLOCK = "ck_us80_falla";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long account;

    long fee;

    long cadetFee;

    long october;

    long november;

    long december;

    long peralta;

    long gomez;

    long sosa;

    long ruiz;

    long diaz;

    long peraltaOct;

    long peraltaNov;

    long peraltaDec;

    long gomezDec;

    long sosaDec;

    long ruizNov;

    long diazDec;

    long cashMethod;

    long cashBox;

    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, cobros, lotes de débito, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, "
                + "billable_concepts, payment_methods, financial_accounts, payments RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");
        nextReceipt = 1;

        account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id",
                Long.class);
        long activo = category("Activo");
        long cadete = category("Cadete");
        fee = concept(activo);
        cadetFee = concept(cadete);
        price(fee, "15000", LocalDate.of(2025, 1, 1));
        price(fee, "18000", today);
        price(cadetFee, "9000", LocalDate.of(2025, 1, 1));

        october = period(2026, 10);
        november = period(2026, 11);
        december = period(2026, 12);

        peralta = member("Juana", "Peralta", 8001, activo);
        gomez = member("Pedro", "Gómez", 8002, activo);
        sosa = member("Lucía", "Sosa", 8003, activo);
        ruiz = member("Carlos", "Ruiz", 8004, activo);
        diaz = member("Tomás", "Díaz", 8005, cadete);

        peraltaOct = charge(peralta, fee, october, "15000");
        peraltaNov = charge(peralta, fee, november, "15000");
        peraltaDec = charge(peralta, fee, december, "15000");
        gomezDec = charge(gomez, fee, december, "15000");
        sosaDec = charge(sosa, fee, december, "15000");
        ruizNov = charge(ruiz, fee, november, "15000");
        diazDec = charge(diaz, cadetFee, december, "9000");

        long cash = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('1.1.1.01.001', 'Caja', 'ASSET', true, true) RETURNING id", Long.class);
        cashBox = jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, "
                + "is_active) VALUES ('CAJA', 'Caja', 'CASH', ?, true) RETURNING id", Long.class, cash);
        cashMethod = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, "
                + "is_active) VALUES ('CASH', 'Efectivo', 'CASH', true) RETURNING id", Long.class);
        markPaid(sosaDec, sosa);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Error de carga' "
                + "WHERE id = ?", Date.valueOf(today.minusDays(5)), ruizNov);
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE charges DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Cuándo se ofrece
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Al cargar un precio: con un precio nuevo y cargos pendientes a otro importe, la previa trae cuántos hay que revaluar")
    void alCargarUnPrecio() {
        HttpResponse<String> response = preview(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(4);
        assertThat(number(response, "$.currentPrice")).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Al corregir el precio del día: si se elimina el de hoy, la previa ofrece volver los cargos ya revaluados al anterior")
    void alCorregirElPrecioDelDia() {
        jdbc.update("UPDATE charges SET amount = 18000 WHERE status = 'PENDING' AND concept_id = ?", fee);
        jdbc.update("DELETE FROM concept_prices WHERE concept_id = ? AND valid_from = ?", fee, Date.valueOf(today));

        HttpResponse<String> response = preview(staff, fee);

        assertThat(number(response, "$.currentPrice")).isEqualByComparingTo("15000");
        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(4);
        assertThat(number(response, "$.charges[0].newAmount")).isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("Sin nada que revaluar: si todos los pendientes ya tienen el importe vigente, la previa trae 0 cargos")
    void sinNadaQueRevaluar() {
        jdbc.update("UPDATE charges SET amount = 18000 WHERE status = 'PENDING' AND concept_id = ?", fee);

        HttpResponse<String> response = preview(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.chargeCount").intValue()).isZero();
        assertThat((List<Object>) JsonPath.read(response.body(), "$.charges")).isEmpty();
    }

    @Test
    @DisplayName("Revaluar más tarde: la previa se puede pedir en cualquier momento, aunque el precio se haya cargado antes")
    void revaluarMasTarde() {
        jdbc.update("UPDATE concept_prices SET valid_from = ? WHERE concept_id = ? AND amount = 18000",
                Date.valueOf(today.minusDays(20)), fee);

        HttpResponse<String> response = preview(staff, fee);

        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("Sin precio vigente: la previa trae currentPrice null y 0 cargos; confirmar responde NO_PRICE y no toca nada")
    void sinPrecioVigente() {
        jdbc.update("DELETE FROM concept_prices WHERE concept_id = ?", fee);

        HttpResponse<String> response = preview(staff, fee);
        HttpResponse<String> confirm = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Object currentPrice = JsonPath.read(response.body(), "$.currentPrice");
        assertThat(currentPrice).isNull();
        assertThat(number(response, "$.chargeCount").intValue()).isZero();
        Errors.verify(confirm, 409, "NO_PRICE");
        assertThat(amount(peraltaDec)).isEqualByComparingTo("15000");
    }

    // ------------------------------------------------------------------
    //  Vista previa
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Resumen: cuántos cargos y socios, el total actual, el total nuevo y la diferencia")
    void resumen() {
        HttpResponse<String> response = preview(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.cancels")).isFalse();
        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(4);
        assertThat(number(response, "$.memberCount").intValue()).isEqualTo(2);
        assertThat(number(response, "$.currentTotal")).isEqualByComparingTo("60000");
        assertThat(number(response, "$.newTotal")).isEqualByComparingTo("72000");
        assertThat(number(response, "$.difference")).isEqualByComparingTo("12000");
        assertThat(number(response, "$.excludedByDebit").intValue()).isZero();
    }

    @Test
    @DisplayName("Detalle: cada cargo a revaluar con su socio, su período, el importe actual y el nuevo; sin pagados, anulados ni de otros conceptos")
    void detalle() {
        HttpResponse<String> response = preview(staff, fee);

        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$.charges");
        assertThat(rows.stream().map(row -> ((Number) row.get("id")).longValue()).toList())
                .containsExactlyInAnyOrder(peraltaOct, peraltaNov, peraltaDec, gomezDec);
        Map<String, Object> row = rows.stream().filter(r -> ((Number) r.get("id")).longValue() == peraltaOct)
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> member = (Map<String, Object>) row.get("member");
        assertThat(((Number) member.get("id")).longValue()).isEqualTo(peralta);
        assertThat(String.valueOf(member.get("memberNumber"))).isEqualTo("8001");
        assertThat(member).containsEntry("firstName", "Juana").containsEntry("lastName", "Peralta");
        @SuppressWarnings("unchecked")
        Map<String, Object> period = (Map<String, Object>) row.get("period");
        assertThat(((Number) period.get("year")).intValue()).isEqualTo(2026);
        assertThat(((Number) period.get("month")).intValue()).isEqualTo(10);
        assertThat(new BigDecimal(String.valueOf(row.get("currentAmount")))).isEqualByComparingTo("15000");
        assertThat(new BigDecimal(String.valueOf(row.get("newAmount")))).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Anulación por precio cero: con precio vigente $0, la previa dice que anula y los cargos no tienen importe nuevo")
    void anulacionPorPrecioCero() {
        jdbc.update("UPDATE concept_prices SET amount = 0 WHERE concept_id = ? AND valid_from = ?", fee,
                Date.valueOf(today));

        HttpResponse<String> response = preview(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.cancels")).isTrue();
        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(4);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$.charges");
        assertThat(rows).hasSize(4).allSatisfy(row -> assertThat(row.get("newAmount")).isNull());
    }

    @Test
    @DisplayName("Excluidos por débito: un cargo en un lote presentado sin procesar queda afuera y se cuenta; en borrador o procesado, no")
    void excluidosPorDebito() {
        debit(gomezDec, gomez, "PRESENTED");
        debit(peraltaOct, peralta, "DRAFT");
        debit(peraltaNov, peralta, "PROCESSED");

        HttpResponse<String> response = preview(staff, fee);

        assertThat(number(response, "$.excludedByDebit").intValue()).isEqualTo(1);
        assertThat(number(response, "$.chargeCount").intValue()).isEqualTo(3);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$.charges");
        assertThat(rows.stream().map(row -> ((Number) row.get("id")).longValue()).toList())
                .containsExactlyInAnyOrder(peraltaOct, peraltaNov, peraltaDec);
    }

    // ------------------------------------------------------------------
    //  Qué se revalúa
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Pendientes al precio vigente: confirmar pasa los pendientes a $18.000; la respuesta dice cuántos")
    void pendientesAlPrecioVigente() {
        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.revalued").intValue()).isEqualTo(4);
        assertThat(number(response, "$.cancelled").intValue()).isZero();
        assertThat(number(response, "$.excludedByDebit").intValue()).isZero();
        for (long charge : new long[] {peraltaOct, peraltaNov, peraltaDec, gomezDec}) {
            assertThat(amount(charge)).as("cargo %d", charge).isEqualByComparingTo("18000");
            assertThat(status(charge)).isEqualTo("PENDING");
        }
    }

    @Test
    @DisplayName("Pendientes al precio vigente: también si el precio baja")
    void tambienSiBaja() {
        jdbc.update("UPDATE concept_prices SET amount = 12000 WHERE concept_id = ? AND valid_from = ?", fee,
                Date.valueOf(today));

        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        assertThat(amount(gomezDec)).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Toda la deuda: los tres meses pendientes de un mismo socio se revalúan, no solo el del mes en curso")
    void todaLaDeuda() {
        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        assertThat(amount(peraltaOct)).isEqualByComparingTo("18000");
        assertThat(amount(peraltaNov)).isEqualByComparingTo("18000");
        assertThat(amount(peraltaDec)).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Precio cero: confirmar anula los pendientes con la fecha de hoy y un motivo, sin dejarlos en $0")
    void precioCero() {
        jdbc.update("UPDATE concept_prices SET amount = 0 WHERE concept_id = ? AND valid_from = ?", fee,
                Date.valueOf(today));

        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.cancelled").intValue()).isEqualTo(4);
        assertThat(number(response, "$.revalued").intValue()).isZero();
        for (long charge : new long[] {peraltaOct, peraltaNov, peraltaDec, gomezDec}) {
            Map<String, Object> row = row(charge);
            assertThat(row.get("status")).as("cargo %d", charge).isEqualTo("CANCELLED");
            assertThat(row.get("cancelled_on").toString()).isEqualTo(today.toString());
            assertThat((String) row.get("cancelled_reason")).isNotBlank();
            assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("15000");
        }
    }

    // ------------------------------------------------------------------
    //  Qué no se toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cargos pagados: el cobrado sigue pagado y con su importe")
    void cargosPagados() {
        Map<String, Object> before = row(sosaDec);

        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        assertThat(row(sosaDec)).isEqualTo(before);
    }

    @Test
    @DisplayName("Cargos anulados: el anulado sigue anulado, con su importe, su fecha y su motivo")
    void cargosAnulados() {
        Map<String, Object> before = row(ruizNov);

        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        assertThat(row(ruizNov)).isEqualTo(before);
    }

    @Test
    @DisplayName("Cargos en débito presentado: el cargo del lote presentado no cambia, y la respuesta lo cuenta como excluido")
    void cargosEnDebitoPresentado() {
        debit(gomezDec, gomez, "PRESENTED");

        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.revalued").intValue()).isEqualTo(3);
        assertThat(number(response, "$.excludedByDebit").intValue()).isEqualTo(1);
        assertThat(amount(gomezDec)).isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("Otros conceptos: los cargos de la cuota Cadete no cambian")
    void otrosConceptos() {
        Map<String, Object> before = row(diazDec);

        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        assertThat(row(diazDec)).isEqualTo(before);
    }

    @Test
    @DisplayName("Descripción y cuenta: el cargo revaluado conserva descripción, cuenta, concepto, período, socio y vencimiento")
    void descripcionYCuenta() {
        Map<String, Object> before = row(gomezDec);

        assertThat(confirm(staff, fee).statusCode()).isEqualTo(200);

        Map<String, Object> after = row(gomezDec);
        for (String column : new String[] {"description", "income_account_id", "concept_id", "billing_period_id",
                "member_id", "billed_to_person_id", "due_date", "status"}) {
            assertThat(after.get(column)).as(column).isEqualTo(before.get(column));
        }
    }

    @Test
    @DisplayName("Cobrado en el medio: un cargo cobrado entre la previa y la confirmación no se revalúa")
    void cobradoEnElMedio() {
        assertThat(number(preview(staff, fee), "$.chargeCount").intValue()).isEqualTo(4);
        markPaid(gomezDec, gomez);

        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(number(response, "$.revalued").intValue()).isEqualTo(3);
        assertThat(amount(gomezDec)).isEqualByComparingTo("15000");
        assertThat(status(gomezDec)).isEqualTo("PAID");
    }

    // ------------------------------------------------------------------
    //  Confirmación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("No revaluar: pedir la previa no cambia ningún cargo ni el precio")
    void laPreviaNoCambiaNada() {
        List<Map<String, Object>> before = allCharges();

        assertThat(preview(staff, fee).statusCode()).isEqualTo(200);
        assertThat(preview(staff, fee).statusCode()).isEqualTo(200);

        assertThat(allCharges()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM concept_prices WHERE concept_id = ?", Integer.class,
                fee)).isEqualTo(2);
    }

    @Test
    @DisplayName("Atomicidad: si falla la escritura de un cargo, ninguno queda revaluado")
    void atomicidad() {
        jdbc.execute("ALTER TABLE charges ADD CONSTRAINT " + BLOCK + " CHECK (NOT (id = " + peraltaDec
                + " AND amount = 18000)) NOT VALID");
        List<Map<String, Object>> before = allCharges();

        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isNotEqualTo(200);
        assertThat(allCharges()).isEqualTo(before);
    }

    @Test
    @DisplayName("Atomicidad: con precio cero, si falla la anulación de un cargo, ninguno queda anulado")
    void atomicidadAlAnular() {
        jdbc.update("UPDATE concept_prices SET amount = 0 WHERE concept_id = ? AND valid_from = ?", fee,
                Date.valueOf(today));
        jdbc.execute("ALTER TABLE charges ADD CONSTRAINT " + BLOCK + " CHECK (NOT (id = " + peraltaDec
                + " AND status = 'CANCELLED')) NOT VALID");
        List<Map<String, Object>> before = allCharges();

        HttpResponse<String> response = confirm(staff, fee);

        assertThat(response.statusCode()).as(response.body()).isNotEqualTo(200);
        assertThat(allCharges()).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador recibe FORBIDDEN al confirmar y nada cambia; el administrador sí puede")
    void soloSecretariaYAdministrador() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(confirm(loggedIn("contador@gmail.com"), fee), 403, "FORBIDDEN");
        assertThat(amount(gomezDec)).isEqualByComparingTo("15000");

        HttpResponse<String> admin = confirm(loggedIn("admin@gmail.com"), fee);
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(amount(gomezDec)).isEqualByComparingTo("18000");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Concepto inexistente: la previa y la confirmación responden 404 CONCEPT_NOT_FOUND")
    void conceptoInexistente() {
        Errors.verify(preview(staff, 9999), 404, "CONCEPT_NOT_FOUND");
        Errors.verify(confirm(staff, 9999), 404, "CONCEPT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la previa y la confirmación responden 401 UNAUTHENTICATED y nada cambia")
    void sinSesion() {
        Errors.verify(preview(new Client(port), fee), 401, "UNAUTHENTICATED");
        Errors.verify(confirm(new Client(port), fee), 401, "UNAUTHENTICATED");
        assertThat(amount(gomezDec)).isEqualByComparingTo("15000");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long concept) {
        return "/api/billable-concepts/" + concept + "/revaluation";
    }

    private static HttpResponse<String> preview(Client client, long concept) {
        return client.get(url(concept));
    }

    private static HttpResponse<String> confirm(Client client, long concept) {
        return client.post(url(concept), "{}");
    }

    private static BigDecimal number(HttpResponse<String> response, String path) {
        Object value = JsonPath.read(response.body(), path);
        assertThat(value).as(path + " en " + response.body()).isNotNull();
        return new BigDecimal(String.valueOf(value));
    }

    private Map<String, Object> row(long charge) {
        return jdbc.queryForMap("SELECT id, billing_period_id, member_id, billed_to_person_id, concept_id, "
                + "description, amount, income_account_id, due_date, status::text AS status, payment_id, "
                + "cancelled_on, cancelled_reason FROM charges WHERE id = ?", charge);
    }

    private List<Map<String, Object>> allCharges() {
        return jdbc.queryForList("SELECT id, amount, status::text AS status, cancelled_on, cancelled_reason "
                + "FROM charges ORDER BY id");
    }

    private BigDecimal amount(long charge) {
        return jdbc.queryForObject("SELECT amount FROM charges WHERE id = ?", BigDecimal.class, charge);
    }

    private String status(long charge) {
        return jdbc.queryForObject("SELECT status::text FROM charges WHERE id = ?", String.class, charge);
    }

    private long category(String name) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES (?, true, ?) RETURNING id", Long.class, name, account);
    }

    private long concept(long category) {
        return jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
    }

    private void price(long concept, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)", concept,
                new BigDecimal(amount), Date.valueOf(validFrom));
    }

    private long period(int year, int month) {
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date, status, generated_at) "
                + "VALUES (?, ?, ?, 'GENERATED', now()) RETURNING id", Long.class, year, month,
                Date.valueOf(LocalDate.of(year, month, 10)));
    }

    private long member(String firstName, String lastName, int number, long category) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1980-01-01') RETURNING id", Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                number, category);
    }

    private long charge(long member, long concept, long period, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'MEMBERSHIP', ?, 'Cuota societaria', ?, ?, 'PENDING') RETURNING id", Long.class,
                period, member, person, concept, new BigDecimal(amount), account);
    }

    private void markPaid(long charge, long member) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        BigDecimal total = amount(charge);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "RETURNING id", Long.class, String.format("S-%06d", nextReceipt++), person, cashMethod, cashBox,
                Date.valueOf(today), total, staffUser);
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id = ?", payment, charge);
    }

    /** El cargo en un lote de débito de diciembre en ese estado. */
    private void debit(long charge, long member, String status) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        long method = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, "
                + "is_active) VALUES (?, 'Débito', 'BANK', true) RETURNING id", Long.class, "DEB" + charge);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, '0110599520000001234567', DATE '2025-01-01') RETURNING id",
                Long.class, person, method);
        long batch = jdbc.queryForObject("INSERT INTO debit_batches (billing_period_id, status, presented_on, "
                + "processed_on) VALUES (?, CAST(? AS debit_batch_status), ?, ?) RETURNING id", Long.class, december,
                status, "DRAFT".equals(status) ? null : Date.valueOf(today.minusDays(2)),
                "PROCESSED".equals(status) ? Date.valueOf(today.minusDays(1)) : null);
        String result = "PROCESSED".equals(status) ? "REJECTED" : "PENDING";
        long item = jdbc.queryForObject("INSERT INTO debit_batch_items (debit_batch_id, debit_mandate_id, reference, "
                + "amount, result, rejection_reason) VALUES (?, ?, ?, 15000, CAST(? AS debit_item_result), ?) "
                + "RETURNING id", Long.class, batch, mandate, "REF-" + charge, result,
                "REJECTED".equals(result) ? "Fondos insuficientes" : null);
        jdbc.update("INSERT INTO debit_batch_item_charges (debit_batch_item_id, charge_id) VALUES (?, ?)", item,
                charge);
    }
}
