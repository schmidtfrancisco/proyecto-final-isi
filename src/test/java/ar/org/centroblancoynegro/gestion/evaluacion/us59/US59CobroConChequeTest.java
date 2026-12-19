package ar.org.centroblancoynegro.gestion.evaluacion.us59;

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
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-59 · Registrar un cobro con cheque.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * cobro miran la base para confirmar qué quedó guardado.
 * El contador de la serie de secretaría arranca en 1240, así el primer
 * recibo de cada test es el S-001241.
 * Cuándo se piden los datos, cambiar de medio o de cheque, la advertencia
 * de cheque muy diferido y lo que muestra el recibo son de la pantalla y
 * van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-59 · Registrar un cobro con cheque")
class US59CobroConChequeTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/payments";

    private static final String BLOCK = "us59_block_check";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long category;

    long incomeAccount;

    /** Concepto esporádico del que salen los cargos de prueba. */
    long concept;

    long cashMethod;

    long checkMethod;

    long cashBox;

    /** La cuenta financiera de cheques en cartera. */
    long portfolio;

    long member;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, pagos, cheques, correos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, billable_concepts, "
                + "payment_methods, financial_accounts, accounting_periods, email_deliveries "
                + "RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name, last_desk_receipt_number, last_collector_receipt_number, "
                + "last_income_receipt_number) VALUES (1, 'Centro Blanco y Negro', 1240, 0, 0) "
                + "ON CONFLICT (id) DO UPDATE SET last_desk_receipt_number = 1240, last_collector_receipt_number = 0, "
                + "last_income_receipt_number = 0, special_price_default_category = NULL, enrollment_concept_id = NULL");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 5900;

        incomeAccount = createAccount("4.1.1.01.001", "Cuotas sociales", "INCOME");
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo mayor', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'CUOTA', 'Cuota', ?) RETURNING id", Long.class, incomeAccount);
        cashBox = financialAccount("CAJA", "Caja sede", "CASH", createAccount("1.1.1.01.001", "Caja", "ASSET"));
        portfolio = financialAccount("CHQ", "Cheques en cartera", "CHECKS",
                createAccount("1.1.1.01.004", "Valores a depositar", "ASSET"));
        cashMethod = paymentMethod("CASH", "Efectivo", "CASH");
        checkMethod = paymentMethod("CHECK", "Cheque", "CHECKS");
        member = createMember("Juana", "Peralta");
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE checks DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Cuándo se pide el cheque
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cartera sin cheque: un cobro a la cartera sin cheque responde VALIDATION_ERROR y no registra nada")
    void carteraSinCheque() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, null));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("check");
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Otra cuenta no lleva cheque: un cobro a una caja con cheque responde VALIDATION_ERROR y no registra nada")
    void otraCuentaNoLlevaCheque() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), cashMethod, cashBox,
                check("1001", "Banco Nación", "8500.00", today, today)));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("check");
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Otra cuenta no lleva cheque: un cobro en efectivo sin cheque se registra igual que antes, con check en null")
    void cobroSinChequeSigueIgual() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), cashMethod, cashBox, null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((Object) JsonPath.read(response.body(), "$.check")).isNull();
        assertThat(count("checks")).isZero();
    }

    // ------------------------------------------------------------------
    //  Los datos del cheque
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cheque válido: queda un cheque recibido con sus datos, asociado al pago, y vuelve en la respuesta")
    void chequeValido() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "12000.50");
        LocalDate issued = today.minusDays(5);
        LocalDate due = today.plusDays(10);

        HttpResponse<String> response = staff.post(URL, request(List.of(march, april), checkMethod, portfolio,
                check("4417823", "Banco Nación", "20500.50", issued, due)));

        assertThat(response.statusCode()).isEqualTo(201);
        String body = response.body();
        long payment = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertThat((String) JsonPath.read(body, "$.check.number")).isEqualTo("4417823");
        assertThat((String) JsonPath.read(body, "$.check.bank")).isEqualTo("Banco Nación");
        assertThat(new BigDecimal(JsonPath.read(body, "$.check.amount").toString())).isEqualByComparingTo("20500.50");
        assertThat((String) JsonPath.read(body, "$.check.issueDate")).isEqualTo(issued.toString());
        assertThat((String) JsonPath.read(body, "$.check.dueDate")).isEqualTo(due.toString());
        assertThat((Boolean) JsonPath.read(body, "$.check.isElectronic")).isFalse();
        assertThat((Object) JsonPath.read(body, "$.check.issuerName")).isNull();
        assertThat((Object) JsonPath.read(body, "$.check.issuerTaxId")).isNull();

        List<Map<String, Object>> checks = checkRows();
        assertThat(checks).hasSize(1);
        Map<String, Object> row = checks.get(0);
        assertThat(((Number) JsonPath.read(body, "$.check.id")).longValue())
                .isEqualTo(((Number) row.get("id")).longValue());
        assertThat(row.get("direction")).isEqualTo("RECEIVED");
        assertThat(row.get("check_number")).isEqualTo("4417823");
        assertThat(row.get("bank_name")).isEqualTo("Banco Nación");
        assertThat(new BigDecimal(row.get("amount").toString())).isEqualByComparingTo("20500.50");
        assertThat(row.get("issue_date").toString()).isEqualTo(issued.toString());
        assertThat(row.get("due_date").toString()).isEqualTo(due.toString());
        assertThat(row.get("is_electronic")).isEqualTo(false);
        assertThat(((Number) row.get("payment_id")).longValue()).isEqualTo(payment);
        assertThat(chargeStatus(march)).isEqualTo("PAID");
        assertThat(chargeStatus(april)).isEqualTo("PAID");
    }

    @Test
    @DisplayName("Datos obligatorios: sin número, banco, importe, fecha de emisión o fecha de pago responde VALIDATION_ERROR")
    void datosObligatorios() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        for (String field : List.of("number", "bank", "amount", "issueDate", "dueDate")) {
            Map<String, Object> check = check("1001", "Banco Nación", "8500.00", today, today);
            check.remove(field);
            HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, check));
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(field)
                    .contains("check." + field);
        }
        Map<String, Object> blank = check("   ", "Banco Nación", "8500.00", today, today);
        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, blank));
        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("check.number");
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Fechas coherentes: una fecha de pago anterior a la de emisión responde CHECK_DUE_BEFORE_ISSUE")
    void fechasCoherentes() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today.minusDays(1))));

        Errors.verify(response, 400, "CHECK_DUE_BEFORE_ISSUE");
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Cheque vencido: con fecha de pago de hace 31 días responde CHECK_EXPIRED y no registra nada")
    void chequeVencido() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        LocalDate due = today.minusDays(31);

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", due.minusDays(5), due)));

        Errors.verify(response, 400, "CHECK_EXPIRED");
        assertThat((String) JsonPath.read(response.body(), "$.details.dueDate")).isEqualTo(due.toString());
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Cheque al día: con fecha de pago de hoy y con la de hace exactamente 30 días se registra")
    void chequeAlDia() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "8500.00");
        LocalDate limit = today.minusDays(30);

        HttpResponse<String> todayCheck = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today)));
        HttpResponse<String> limitCheck = staff.post(URL, request(List.of(april), checkMethod, portfolio,
                check("1002", "Banco Nación", "8500.00", limit.minusDays(2), limit)));

        assertThat(todayCheck.statusCode()).isEqualTo(201);
        assertThat(limitCheck.statusCode()).isEqualTo(201);
        assertThat(count("checks")).isEqualTo(2);
    }

    @Test
    @DisplayName("Cheque muy diferido: con fecha de pago a 90 días se registra (la advertencia es de la pantalla)")
    void chequeMuyDiferido() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today.plusDays(90))));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(count("checks")).isEqualTo(1);
    }

    @Test
    @DisplayName("Librador opcional: el librador y su CUIT quedan registrados; el CUIT con guiones se guarda solo con los dígitos")
    void libradorOpcional() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        Map<String, Object> check = check("1001", "Banco Nación", "8500.00", today, today);
        check.put("issuerName", "Ferretería El Tornillo SRL");
        check.put("issuerTaxId", "30-71234567-8");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, check));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.check.issuerName")).isEqualTo("Ferretería El Tornillo SRL");
        assertThat((String) JsonPath.read(response.body(), "$.check.issuerTaxId")).isEqualTo("30712345678");
        Map<String, Object> row = checkRows().get(0);
        assertThat(row.get("issuer_name")).isEqualTo("Ferretería El Tornillo SRL");
        assertThat(row.get("issuer_tax_id")).isEqualTo("30712345678");
    }

    @Test
    @DisplayName("CUIT inválido: con 10 dígitos o con letras responde VALIDATION_ERROR en check.issuerTaxId")
    void cuitInvalido() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        for (String taxId : List.of("30-7123456-8", "30-7123456A-8")) {
            Map<String, Object> check = check("1001", "Banco Nación", "8500.00", today, today);
            check.put("issuerTaxId", taxId);
            HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, check));
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(taxId)
                    .contains("check.issuerTaxId");
        }
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Cheque electrónico: marcado como electrónico queda registrado así")
    void chequeElectronico() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        Map<String, Object> check = check("1001", "Banco Nación", "8500.00", today, today);
        check.put("isElectronic", true);

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio, check));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((Boolean) JsonPath.read(response.body(), "$.check.isElectronic")).isTrue();
        assertThat(checkRows().get(0).get("is_electronic")).isEqualTo(true);
    }

    @Test
    @DisplayName("Importe positivo: un cheque de importe cero o negativo responde VALIDATION_ERROR en check.amount")
    void importePositivo() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        for (String amount : List.of("0", "-8500.00")) {
            HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                    check("1001", "Banco Nación", amount, today, today)));
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(amount)
                    .contains("check.amount");
        }
        assertNothingSaved(march);
    }

    @Test
    @DisplayName("Cheque repetido: el mismo banco y número que un cheque vigente responde CHECK_ALREADY_REGISTERED")
    void chequeRepetido() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "8500.00");
        assertThat(staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today))).statusCode()).isEqualTo(201);

        HttpResponse<String> response = staff.post(URL, request(List.of(april), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today)));

        Errors.verify(response, 409, "CHECK_ALREADY_REGISTERED");
        assertThat(count("payments")).isEqualTo(1);
        assertThat(count("checks")).isEqualTo(1);
        assertThat(chargeStatus(april)).isEqualTo("PENDING");
        assertThat(deskCounter()).isEqualTo(1241);
    }

    @Test
    @DisplayName("Cheque repetido: el mismo número en otro banco no es repetido y se registra")
    void mismoNumeroOtroBanco() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "8500.00");
        assertThat(staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today))).statusCode()).isEqualTo(201);

        HttpResponse<String> response = staff.post(URL, request(List.of(april), checkMethod, portfolio,
                check("1001", "Banco Provincia", "8500.00", today, today)));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(count("checks")).isEqualTo(2);
    }

    @Test
    @DisplayName("Repetir un cheque anulado: el mismo banco y número que un cheque anulado se registra normalmente")
    void repetirUnChequeAnulado() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "8500.00");
        assertThat(staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today))).statusCode()).isEqualTo(201);
        jdbc.update("UPDATE checks SET status = 'CANCELLED', cancelled_reason = 'Error de carga'");

        HttpResponse<String> response = staff.post(URL, request(List.of(april), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today)));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM checks WHERE status = 'IN_PORTFOLIO'", Integer.class))
                .isEqualTo(1);
        assertThat(count("checks")).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Un cheque por pago
    // ------------------------------------------------------------------

    @Test
    @DisplayName("El importe cierra: un cheque de $20.000 para un total de $20.500 responde CHECK_AMOUNT_MISMATCH con la diferencia")
    void elImporteCierra() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        long april = charge(YearMonth.of(2026, 4), "12000.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march, april), checkMethod, portfolio,
                check("1001", "Banco Nación", "20000.00", today, today)));

        Errors.verify(response, 400, "CHECK_AMOUNT_MISMATCH");
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.details.totalAmount").toString()))
                .isEqualByComparingTo("20500.00");
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.details.difference").toString()).abs())
                .isEqualByComparingTo("500.00");
        assertNothingSaved(march);
        assertThat(chargeStatus(april)).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------
    //  Cómo queda y lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("En cartera: el cheque queda IN_PORTFOLIO, en la respuesta y en la base")
    void enCartera() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today)));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.check.status")).isEqualTo("IN_PORTFOLIO");
        assertThat(checkRows().get(0).get("status")).isEqualTo("IN_PORTFOLIO");
    }

    @Test
    @DisplayName("De dónde vino: el cheque queda unido al pago y a ningún otro movimiento")
    void deDondeVino() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today)));

        assertThat(response.statusCode()).isEqualTo(201);
        long payment = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = checkRows().get(0);
        assertThat(((Number) row.get("payment_id")).longValue()).isEqualTo(payment);
        assertThat(row.get("received_cash_transaction_id")).isNull();
        assertThat(row.get("spent_cash_transaction_id")).isNull();
        assertThat(row.get("deposit_transfer_id")).isNull();
    }

    @Test
    @DisplayName("No se deposita: no se registra ninguna transferencia entre cuentas")
    void noSeDeposita() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");

        assertThat(staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("1001", "Banco Nación", "8500.00", today, today))).statusCode()).isEqualTo(201);

        assertThat(count("account_transfers")).isZero();
    }

    @Test
    @DisplayName("Atomicidad: si falla al guardar el cheque, no queda el pago, ni el cheque, ni cargos pagados, ni número consumido")
    void atomicidad() {
        long march = charge(YearMonth.of(2026, 3), "8500.00");
        jdbc.execute("ALTER TABLE checks ADD CONSTRAINT " + BLOCK + " CHECK (check_number <> 'BLOQUEO') NOT VALID");

        HttpResponse<String> response = staff.post(URL, request(List.of(march), checkMethod, portfolio,
                check("BLOQUEO", "Banco Nación", "8500.00", today, today)));

        assertThat(response.statusCode()).isNotEqualTo(201);
        assertNothingSaved(march);
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Ni pago, ni cheque, ni el cargo pagado, ni número de recibo consumido. */
    private void assertNothingSaved(long chargeId) {
        assertThat(count("payments")).isZero();
        assertThat(count("checks")).isZero();
        assertThat(chargeStatus(chargeId)).isEqualTo("PENDING");
        assertThat(deskCounter()).isEqualTo(1240);
    }

    /** Los datos obligatorios de un cheque; los opcionales se agregan con {@code put}. */
    private static Map<String, Object> check(String number, String bank, String amount, LocalDate issueDate,
                                             LocalDate dueDate) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("number", number);
        check.put("bank", bank);
        check.put("amount", new BigDecimal(amount));
        check.put("issueDate", issueDate);
        check.put("dueDate", dueDate);
        return check;
    }

    private String request(List<Long> chargeIds, long methodId, long accountId, Map<String, Object> check) {
        String ids = chargeIds.stream().map(String::valueOf).collect(Collectors.joining(", ", "[", "]"));
        return "{\"memberId\": " + member + ", \"chargeIds\": " + ids + ", \"payerPersonId\": " + personOf(member)
                + ", \"paymentMethodId\": " + methodId + ", \"financialAccountId\": " + accountId
                + ", \"paidOn\": \"" + today + "\", \"check\": " + json(check) + "}";
    }

    private static String json(Map<String, Object> map) {
        if (map == null) {
            return "null";
        }
        return map.entrySet().stream().map(e -> "\"" + e.getKey() + "\": " + value(e.getValue()))
                .collect(Collectors.joining(", ", "{", "}"));
    }

    private static String value(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        return "\"" + value + "\"";
    }

    private List<Map<String, Object>> checkRows() {
        return jdbc.queryForList("SELECT k.*, k.direction::text AS direction, k.status::text AS status "
                + "FROM checks k ORDER BY id");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long deskCounter() {
        return jdbc.queryForObject("SELECT last_desk_receipt_number FROM club_settings", Long.class);
    }

    private String chargeStatus(long id) {
        return jdbc.queryForObject("SELECT status::text FROM charges WHERE id = ?", String.class, id);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private long createAccount(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type,
                accountId);
    }

    private long paymentMethod(String code, String name, String accountType) {
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, true) RETURNING id", Long.class, code, name, accountType);
    }

    private long createMember(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-03-14') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /** Un cargo pendiente del socio, reclamado a él mismo. */
    private long charge(YearMonth month, String amount) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period(month), member,
                personOf(member), concept, "Cuota societaria - " + month, new BigDecimal(amount), incomeAccount);
    }
}
