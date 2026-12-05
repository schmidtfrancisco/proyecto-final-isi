package ar.org.centroblancoynegro.gestion.evaluacion.us99;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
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
 * Tests ocultos de la US-99 · Editar la configuración del club.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Aviso al cambiar la tolerancia" es de la
 * pantalla y va en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-99 · Editar la configuración del club")
class US99EditarConfiguracionDelClubTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    /** Un navegador con la sesión del administrador ya iniciada. */
    Client admin;

    long incomeAccount;
    long fullMember;
    long enrollment;

    /** Medio de pago y cuenta financiera para los recibos; se crean la primera vez que hacen falta. */
    Long financialAccount;
    Long paymentMethod;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas, incluida la configuración.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods, disciplines, payments, payment_methods, financial_accounts, collectors, "
                + "cash_transactions RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro', grace_period_days = 10, "
                + "payment_due_day = 10, morosity_prolonged = 60, special_price_default_category = NULL, "
                + "enrollment_concept_id = NULL, last_desk_receipt_number = 0, "
                + "last_collector_receipt_number = 0, last_income_receipt_number = 0");
        financialAccount = null;
        paymentMethod = null;

        new TestData(jdbc).createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        admin = loggedIn("admin@gmail.com");

        incomeAccount = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type) "
                + "VALUES ('4.1.1.01.001', 'Inscripciones', 'INCOME') RETURNING id", Long.class);
        fullMember = createCategory("Pleno", true);
        enrollment = createOtherConcept("INS", "Inscripción", true, true, "15000.00");
    }

    // ------------------------------------------------------------------
    //  Ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Valores actuales: trae los plazos, la categoría, el concepto y el próximo número de cada talonario")
    void valoresActuales() {
        configure(fullMember, enrollment);
        jdbc.update("UPDATE club_settings SET club_name = 'Club de prueba', grace_period_days = 15, "
                + "payment_due_day = 12, morosity_prolonged = 75, last_desk_receipt_number = 1520, "
                + "last_collector_receipt_number = 340, last_income_receipt_number = 80 WHERE id = 1");

        HttpResponse<String> response = admin.get("/api/club-settings");

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat((String) JsonPath.read(body, "$.clubName")).isEqualTo("Club de prueba");
        assertThat(number(body, "$.gracePeriodDays")).isEqualTo(15);
        assertThat(number(body, "$.paymentDueDay")).isEqualTo(12);
        assertThat(number(body, "$.morosityProlongedDays")).isEqualTo(75);
        assertThat(number(body, "$.fullMemberCategory.id")).isEqualTo(fullMember);
        assertThat((String) JsonPath.read(body, "$.fullMemberCategory.name")).isEqualTo("Pleno");
        assertThat(number(body, "$.enrollmentConcept.id")).isEqualTo(enrollment);
        assertThat((String) JsonPath.read(body, "$.enrollmentConcept.name")).isEqualTo("Inscripción");
        assertThat(new BigDecimal(JsonPath.read(body, "$.enrollmentConcept.currentPrice").toString()))
                .isEqualByComparingTo("15000");
        assertThat(number(body, "$.receiptBooks.desk.nextNumber")).isEqualTo(1521);
        assertThat(number(body, "$.receiptBooks.collector.nextNumber")).isEqualTo(341);
        assertThat(number(body, "$.receiptBooks.income.nextNumber")).isEqualTo(81);
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.desk.locked")).isFalse();
        assertThat((Boolean) JsonPath.read(body, "$.hasGroups")).isFalse();
    }

    @Test
    @DisplayName("Configuración incompleta: sin categoría ni concepto, los dos vienen vacíos")
    void configuracionIncompleta() {
        String body = admin.get("/api/club-settings").body();

        assertThat((Object) JsonPath.read(body, "$.fullMemberCategory")).isNull();
        assertThat((Object) JsonPath.read(body, "$.enrollmentConcept")).isNull();
    }

    @Test
    @DisplayName("Algo configurado se desactivó: la categoría y el concepto vienen marcados como inactivos")
    void algoConfiguradoSeDesactivo() {
        configure(fullMember, enrollment);
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", fullMember);
        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", enrollment);

        String body = admin.get("/api/club-settings").body();

        assertThat((Boolean) JsonPath.read(body, "$.fullMemberCategory.isActive")).isFalse();
        assertThat((Boolean) JsonPath.read(body, "$.enrollmentConcept.isActive")).isFalse();
    }

    @Test
    @DisplayName("Concepto de inscripción incompleto: se informa si no tiene cuenta de ingreso ni precio vigente")
    void conceptoDeInscripcionIncompleto() {
        long incomplete = createOtherConcept("INS2", "Inscripción nueva", true, false, null);
        // Un precio que todavía no rige: no hay precio vigente.
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 9000, DATE '2099-01-01')",
                incomplete);
        configure(fullMember, incomplete);

        String body = admin.get("/api/club-settings").body();

        assertThat((Boolean) JsonPath.read(body, "$.enrollmentConcept.hasIncomeAccount")).isFalse();
        assertThat((Object) JsonPath.read(body, "$.enrollmentConcept.currentPrice")).isNull();

        configure(fullMember, enrollment);
        String complete = admin.get("/api/club-settings").body();
        assertThat((Boolean) JsonPath.read(complete, "$.enrollmentConcept.hasIncomeAccount")).isTrue();
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Guardar: los valores válidos quedan guardados")
    void guardar() {
        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Club de prueba", 15, 12, 75, fullMember, enrollment, null, null, null));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = settingsRow();
        assertThat(row.get("club_name")).isEqualTo("Club de prueba");
        assertThat(((Number) row.get("grace_period_days")).intValue()).isEqualTo(15);
        assertThat(((Number) row.get("payment_due_day")).intValue()).isEqualTo(12);
        assertThat(((Number) row.get("morosity_prolonged")).intValue()).isEqualTo(75);
        assertThat(((Number) row.get("special_price_default_category")).longValue()).isEqualTo(fullMember);
        assertThat(((Number) row.get("enrollment_concept_id")).longValue()).isEqualTo(enrollment);
        assertThat(number(response.body(), "$.gracePeriodDays")).isEqualTo(15);
    }

    @Test
    @DisplayName("Nombre obligatorio: sin nombre se rechaza y no cambia nada")
    void nombreObligatorio() {
        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "  ", 15, 12, 75, null, null, null, null, null));

        verifyFields(response, "clubName");
        assertThat(settingsRow().get("club_name")).isEqualTo("Centro Blanco y Negro");
    }

    @Test
    @DisplayName("Tolerancia entre 0 y 90: fuera de ese rango se rechaza")
    void toleranciaFueraDeRango() {
        verifyFields(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 91, 10, 120, null, null, null, null, null)), "gracePeriodDays");
        verifyFields(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", -1, 10, 60, null, null, null, null, null)), "gracePeriodDays");

        assertThat(((Number) settingsRow().get("grace_period_days")).intValue()).isEqualTo(10);
    }

    @Test
    @DisplayName("Vencimiento entre 1 y 28: fuera de ese rango se rechaza")
    void vencimientoFueraDeRango() {
        verifyFields(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 0, 60, null, null, null, null, null)), "paymentDueDay");
        verifyFields(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 29, 60, null, null, null, null, null)), "paymentDueDay");

        assertThat(((Number) settingsRow().get("payment_due_day")).intValue()).isEqualTo(10);
    }

    @Test
    @DisplayName("Morosidad prolongada mayor que la tolerancia: igual o menor se rechaza; un día más se acepta")
    void morosidadMayorQueLaTolerancia() {
        verifyFields(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 10, null, null, null, null, null)), "morosityProlongedDays");
        assertThat(((Number) settingsRow().get("morosity_prolonged")).intValue()).isEqualTo(60);

        assertThat(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 11, null, null, null, null, null)).statusCode()).isEqualTo(200);
        assertThat(((Number) settingsRow().get("morosity_prolonged")).intValue()).isEqualTo(11);
    }

    // ------------------------------------------------------------------
    //  Efectos de cada cambio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("El vencimiento no toca los períodos existentes: conservan el que tenían")
    void elVencimientoNoTocaLosPeriodos() {
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) "
                + "VALUES (2026, 11, DATE '2026-11-10') RETURNING id", Long.class);

        assertThat(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 20, 60, null, null, null, null, null)).statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT due_date::text FROM billing_periods WHERE id = ?", String.class, period))
                .isEqualTo("2026-11-10");
        assertThat(((Number) settingsRow().get("payment_due_day")).intValue()).isEqualTo(20);
    }

    // ------------------------------------------------------------------
    //  Categoría de socio pleno
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo categorías activas: elegir una categoría inactiva se rechaza")
    void soloCategoriasActivas() {
        long inactive = createCategory("Adherente", false);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, inactive, null, null, null, null));

        Errors.verify(response, 409, "CATEGORY_INACTIVE");
        assertThat(settingsRow().get("special_price_default_category")).isNull();
    }

    @Test
    @DisplayName("Bloqueada si hay grupos: con un grupo, aunque esté inactivo, no se puede cambiar la categoría")
    void bloqueadaSiHayGrupos() {
        configure(fullMember, enrollment);
        createGroup(false);
        long other = createCategory("Activo", true);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, other, enrollment, null, null, null));

        Errors.verify(response, 409, "FULL_MEMBER_CATEGORY_LOCKED");
        assertThat(((Number) settingsRow().get("special_price_default_category")).longValue()).isEqualTo(fullMember);
        assertThat((Boolean) JsonPath.read(admin.get("/api/club-settings").body(), "$.hasGroups")).isTrue();
    }

    @Test
    @DisplayName("Bloqueada si hay grupos: con la categoría bloqueada y desactivada, se pueden guardar los demás datos")
    void guardarConLaCategoriaBloqueada() {
        configure(fullMember, enrollment);
        createGroup(true);
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", fullMember);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Club de prueba", 10, 10, 60, fullMember, enrollment, null, null, null));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(settingsRow().get("club_name")).isEqualTo("Club de prueba");
    }

    @Test
    @DisplayName("No se puede vaciar la categoría: una vez configurada, dejarla vacía se rechaza")
    void categoriaNoSePuedeVaciar() {
        configure(fullMember, enrollment);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, enrollment, null, null, null));

        verifyFields(response, "fullMemberCategoryId");
        assertThat(((Number) settingsRow().get("special_price_default_category")).longValue()).isEqualTo(fullMember);
    }

    // ------------------------------------------------------------------
    //  Concepto de inscripción
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo conceptos esporádicos activos: un concepto inactivo o de cuota societaria se rechaza")
    void soloConceptosEsporadicosActivos() {
        long inactive = createOtherConcept("INS-V", "Inscripción vieja", false, true, "9000.00");
        long membership = jdbc.queryForObject(
                "SELECT id FROM billable_concepts WHERE member_category_id = ?", Long.class, fullMember);

        HttpResponse<String> inactiveResponse = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, inactive, null, null, null));
        Errors.verify(inactiveResponse, 409, "INVALID_ENROLLMENT_CONCEPT");
        assertThat((String) JsonPath.read(inactiveResponse.body(), "$.details.reason")).isEqualTo("INACTIVE");

        HttpResponse<String> membershipResponse = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, membership, null, null, null));
        Errors.verify(membershipResponse, 409, "INVALID_ENROLLMENT_CONCEPT");
        assertThat((String) JsonPath.read(membershipResponse.body(), "$.details.reason")).isEqualTo("NOT_OTHER");

        assertThat(settingsRow().get("enrollment_concept_id")).isNull();
    }

    @Test
    @DisplayName("No cambia lo ya cobrado: el cargo de inscripción ya generado sigue con su concepto")
    void noCambiaLoYaCobrado() {
        configure(fullMember, enrollment);
        long charge = createEnrollmentCharge(enrollment);
        long other = createOtherConcept("REINS", "Reinscripción", true, true, "8000.00");

        assertThat(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, fullMember, other, null, null, null)).statusCode()).isEqualTo(200);

        assertThat(((Number) settingsRow().get("enrollment_concept_id")).longValue()).isEqualTo(other);
        assertThat(jdbc.queryForObject("SELECT concept_id FROM charges WHERE id = ?", Long.class, charge))
                .isEqualTo(enrollment);
    }

    @Test
    @DisplayName("No se puede vaciar el concepto: una vez configurado, dejarlo vacío se rechaza")
    void conceptoNoSePuedeVaciar() {
        configure(fullMember, enrollment);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, fullMember, null, null, null, null));

        verifyFields(response, "enrollmentConceptId");
        assertThat(((Number) settingsRow().get("enrollment_concept_id")).longValue()).isEqualTo(enrollment);
    }

    // ------------------------------------------------------------------
    //  Talonario de recibos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Número del primer recibo: se guarda el anterior, y el próximo número es el que se escribió")
    void numeroDelPrimerRecibo() {
        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, null, 1521, 341, 81));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = settingsRow();
        assertThat(((Number) row.get("last_desk_receipt_number")).longValue()).isEqualTo(1520);
        assertThat(((Number) row.get("last_collector_receipt_number")).longValue()).isEqualTo(340);
        assertThat(((Number) row.get("last_income_receipt_number")).longValue()).isEqualTo(80);
        assertThat(number(response.body(), "$.receiptBooks.desk.nextNumber")).isEqualTo(1521);
    }

    @Test
    @DisplayName("Bloqueado después del primer recibo: con un pago, aunque esté anulado, el talonario de secretaría no se cambia")
    void bloqueadoDespuesDelPrimerRecibo() {
        jdbc.update("UPDATE club_settings SET last_desk_receipt_number = 1521 WHERE id = 1");
        createPayment("001521", true);

        HttpResponse<String> response = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, null, 2000, null, null));

        Errors.verify(response, 409, "RECEIPT_BOOK_LOCKED");
        assertThat((String) JsonPath.read(response.body(), "$.details.book")).isEqualTo("DESK");
        assertThat(((Number) settingsRow().get("last_desk_receipt_number")).longValue()).isEqualTo(1521);

        String body = admin.get("/api/club-settings").body();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.desk.locked")).isTrue();
        assertThat(number(body, "$.receiptBooks.desk.nextNumber")).isEqualTo(1522);
    }

    @Test
    @DisplayName("Cada talonario por separado: un pago de cobrador bloquea solo el de cobradores")
    void cadaTalonarioPorSeparado() {
        createCollectorPayment("C-000341");

        String body = admin.get("/api/club-settings").body();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.collector.locked")).isTrue();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.desk.locked")).isFalse();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.income.locked")).isFalse();

        assertThat(admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, null, 1521, null, 81)).statusCode()).isEqualTo(200);
        Map<String, Object> row = settingsRow();
        assertThat(((Number) row.get("last_desk_receipt_number")).longValue()).isEqualTo(1520);
        assertThat(((Number) row.get("last_income_receipt_number")).longValue()).isEqualTo(80);

        HttpResponse<String> locked = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, null, null, 500, null));
        Errors.verify(locked, 409, "RECEIPT_BOOK_LOCKED");
        assertThat((String) JsonPath.read(locked.body(), "$.details.book")).isEqualTo("COLLECTOR");
    }

    @Test
    @DisplayName("Cada talonario por separado: un ingreso vario con recibo bloquea solo el de ingresos varios")
    void talonarioDeIngresosVarios() {
        createIncomeWithReceipt("000081");

        String body = admin.get("/api/club-settings").body();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.income.locked")).isTrue();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.desk.locked")).isFalse();
        assertThat((Boolean) JsonPath.read(body, "$.receiptBooks.collector.locked")).isFalse();

        HttpResponse<String> locked = admin.put("/api/club-settings", settings(
                "Centro Blanco y Negro", 10, 10, 60, null, null, null, null, 500));
        Errors.verify(locked, 409, "RECEIPT_BOOK_LOCKED");
        assertThat((String) JsonPath.read(locked.body(), "$.details.book")).isEqualTo("INCOME");
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo el administrador: la secretaría no puede ver ni guardar la configuración")
    void soloElAdministrador() {
        new TestData(jdbc).createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        Errors.verify(staff.get("/api/club-settings"), 403, "FORBIDDEN");
        Errors.verify(staff.put("/api/club-settings", settings(
                "Otro nombre", 10, 10, 60, null, null, null, null, null)), 403, "FORBIDDEN");

        assertThat(settingsRow().get("club_name")).isEqualTo("Centro Blanco y Negro");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: la configuración responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get("/api/club-settings"), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("Conceptos esporádicos: trae solo los esporádicos, activos e inactivos, con su precio vigente")
    void conceptosEsporadicos() {
        long inactive = createOtherConcept("CARN", "Carnet", false, true, "2500.00");

        HttpResponse<String> response = admin.get("/api/billable-concepts?type=OTHER");

        assertThat(response.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(response.body(), "$[*].id");
        assertThat(ids).extracting(Number::longValue).containsExactlyInAnyOrder(enrollment, inactive);
        List<Boolean> active = JsonPath.read(response.body(), "$[?(@.id == " + inactive + ")].isActive");
        assertThat(active).containsExactly(false);
        List<Object> prices = JsonPath.read(response.body(), "$[?(@.id == " + enrollment + ")].currentPrice");
        assertThat(new BigDecimal(prices.get(0).toString())).isEqualByComparingTo("15000");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private String settings(String name, int grace, int dueDay, int morosity, Long category, Long concept,
            Integer desk, Integer collector, Integer income) {
        return """
                { "clubName": "%s", "gracePeriodDays": %d, "paymentDueDay": %d, "morosityProlongedDays": %d,
                  "fullMemberCategoryId": %s, "enrollmentConceptId": %s,
                  "receiptBooks": { "desk": { "firstNumber": %s }, "collector": { "firstNumber": %s },
                                    "income": { "firstNumber": %s } } }
                """.formatted(name, grace, dueDay, morosity, category, concept, desk, collector, income);
    }

    private void verifyFields(HttpResponse<String> response, String field) {
        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains(field);
    }

    private static long number(String body, String path) {
        return ((Number) JsonPath.read(body, path)).longValue();
    }

    private Map<String, Object> settingsRow() {
        return jdbc.queryForMap("SELECT * FROM club_settings WHERE id = 1");
    }

    private void configure(long category, long concept) {
        jdbc.update("UPDATE club_settings SET special_price_default_category = ?, enrollment_concept_id = ? "
                + "WHERE id = 1", category, concept);
    }

    /** Una categoría con su concepto de cuota por defecto, como la deja la US-12. */
    private long createCategory(String name, boolean active) {
        long id = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES (?, ?) RETURNING id", Long.class, name, active);
        jdbc.update("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true)", id);
        return id;
    }

    /** Un concepto esporádico. Con {@code price} nulo no le carga precio. */
    private long createOtherConcept(String code, String name, boolean active, boolean withAccount, String price) {
        long id = jdbc.queryForObject(
                "INSERT INTO billable_concepts (code, name, charge_type, income_account_id, is_active) "
                        + "VALUES (?, ?, 'OTHER', ?, ?) RETURNING id",
                Long.class, code, name, withAccount ? incomeAccount : null, active);
        if (price != null) {
            jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                    + "VALUES (?, CAST(? AS numeric), DATE '2020-01-01')", id, price);
        }
        return id;
    }

    private void createGroup(boolean active) {
        long discipline = jdbc.queryForObject("INSERT INTO disciplines (name) VALUES ('Natación') RETURNING id",
                Long.class);
        jdbc.update("INSERT INTO discipline_groups (discipline_id, name, is_active) VALUES (?, 'Escuelita', ?)",
                discipline, active);
    }

    private void ensurePaymentSupport() {
        if (financialAccount != null) {
            return;
        }
        long cash = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type) "
                + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET') RETURNING id", Long.class);
        financialAccount = jdbc.queryForObject("INSERT INTO financial_accounts (name, account_type, account_id) "
                + "VALUES ('Caja sede', 'CASH', ?) RETURNING id", Long.class, cash);
        paymentMethod = jdbc.queryForObject("INSERT INTO payment_methods (name) VALUES ('Efectivo') RETURNING id",
                Long.class);
    }

    /** Un pago, anulado o no. Devuelve su id. */
    private long createPayment(String receipt, boolean cancelled) {
        ensurePaymentSupport();
        return jdbc.queryForObject(
                "INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, paid_on, total_amount, "
                        + "status, cancelled_on) VALUES (?, ?, ?, DATE '2026-11-10', 8500, CAST(? AS record_status), ?) "
                        + "RETURNING id",
                Long.class, receipt, paymentMethod, financialAccount, cancelled ? "CANCELLED" : "ACTIVE",
                cancelled ? java.sql.Date.valueOf("2026-11-11") : null);
    }

    private long createMember() {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Juan', 'Pérez') RETURNING id", Long.class);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1500, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, fullMember);
    }

    private long createPeriod() {
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) "
                + "VALUES (2026, 11, DATE '2026-11-10') RETURNING id", Long.class);
    }

    /** Un pago cobrado a domicilio: figura en una asignación de cobranza. */
    private void createCollectorPayment(String receipt) {
        long payment = createPayment(receipt, false);
        long member = createMember();
        long collectorPerson = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Carlos', 'Ibáñez') RETURNING id", Long.class);
        long collector = jdbc.queryForObject("INSERT INTO collectors (person_id, financial_account_id) "
                + "VALUES (?, ?) RETURNING id", Long.class, collectorPerson, financialAccount);
        jdbc.update("INSERT INTO collection_assignments (collector_id, member_id, billing_period_id, result, "
                + "visited_on, payment_id) VALUES (?, ?, ?, 'COLLECTED', DATE '2026-11-10', ?)",
                collector, member, createPeriod(), payment);
    }

    /** Un ingreso vario con número de recibo. */
    private void createIncomeWithReceipt(String receipt) {
        ensurePaymentSupport();
        jdbc.update("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, third_party_name, receipt_number) "
                + "VALUES ('INCOME', ?, ?, ?, DATE '2026-11-10', 'Rifa', 5000, 'Vecinos', ?)",
                incomeAccount, financialAccount, paymentMethod, receipt);
    }

    /** Un cargo de inscripción ya generado con ese concepto. Devuelve su id. */
    private long createEnrollmentCharge(long concept) {
        long member = createMember();
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, concept_id, description, amount, income_account_id) "
                + "VALUES (?, ?, ?, 'OTHER', ?, 'Inscripción', 15000, ?) RETURNING id",
                Long.class, createPeriod(), member, person, concept, incomeAccount);
    }
}
