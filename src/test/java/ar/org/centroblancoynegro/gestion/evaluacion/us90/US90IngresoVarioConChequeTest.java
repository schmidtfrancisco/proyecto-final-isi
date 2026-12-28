package ar.org.centroblancoynegro.gestion.evaluacion.us90;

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
 * Tests ocultos de la US-90 · Registrar un ingreso vario con cheque.
 *
 * Son de caja negra: el ingreso se pide por HTTP al mismo endpoint de la US-68
 * con el cheque adentro, y después se mira la base para confirmar qué quedó.
 *
 * Datos base: la cartera de cheques y la Caja; los medios Cheque de terceros y
 * Efectivo; la cuenta del plan Donaciones y aportes varios (ingreso).
 *
 * Que la cartera quede fijada al elegir el medio, que el cheque se quite al
 * cambiar de medio, que no se pueda agregar un segundo y reemplazarlo antes de
 * confirmar van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-90 · Registrar un ingreso vario con cheque")
class US90IngresoVarioConChequeTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/cash-transactions";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long donations;

    long expenses;

    long wallet;

    long cashBox;

    long cheque;

    long cash;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, financial_accounts, payment_methods, payments, "
                + "cash_transactions, account_transfers, checks, accounting_periods, third_parties "
                + "RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        donations = account("4.1.3.01.001", "Donaciones y aportes varios", "INCOME");
        expenses = account("5.1.1.01.001", "Mantenimiento", "EXPENSE");
        long asset = account("1.1.1.01.001", "Disponibilidades", "ASSET");
        wallet = financialAccount("CARTERA", "Cartera de cheques", "CHECKS", asset);
        cashBox = financialAccount("CAJA", "Caja", "CASH", asset);
        cheque = paymentMethod("CHECK", "Cheque de terceros", "CHECKS");
        cash = paymentMethod("CASH", "Efectivo", "CASH");
    }

    // ------------------------------------------------------------------
    //  Cuándo se piden cheques
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cartera sin cheque: un ingreso a la cartera sin cheque responde VALIDATION_ERROR en check y no registra nada")
    void carteraSinCheque() {
        HttpResponse<String> withCheckMethod = income("45000", wallet, cheque, null);
        Errors.verify(withCheckMethod, 400, "VALIDATION_ERROR");
        assertThat(fields(withCheckMethod)).contains("check");

        HttpResponse<String> withCashMethod = income("45000", wallet, cash, null);
        Errors.verify(withCashMethod, 400, "VALIDATION_ERROR");
        assertThat(fields(withCashMethod)).contains("check");

        assertThat(count("cash_transactions")).isZero();
        assertThat(count("checks")).isZero();
    }

    @Test
    @DisplayName("Cheque sin medio cheque: un cheque con un medio que no es cheque responde VALIDATION_ERROR en check y no registra nada")
    void chequeSinMedioCheque() {
        HttpResponse<String> response = income("45000", cashBox, cash, check("44178230", "Banco Nación"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("check");
        assertThat(count("cash_transactions")).isZero();
        assertThat(count("checks")).isZero();
    }

    // ------------------------------------------------------------------
    //  Los datos del cheque
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cheque válido: queda un cheque recibido en cartera, con sus datos y el importe del ingreso, asociado a ese ingreso")
    void chequeValido() {
        HttpResponse<String> response = income("45000.50", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long income = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = checkOf(income);
        assertThat(row.get("direction")).isEqualTo("RECEIVED");
        assertThat(row.get("check_number")).isEqualTo("44178230");
        assertThat(row.get("bank_name")).isEqualTo("Banco Nación");
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("45000.50");
        assertThat(row.get("issue_date").toString()).isEqualTo(today.minusDays(5).toString());
        assertThat(row.get("due_date").toString()).isEqualTo(today.plusDays(10).toString());
        assertThat(row.get("status")).isEqualTo("IN_PORTFOLIO");
        assertThat(count("checks")).isEqualTo(1);
    }

    @Test
    @DisplayName("Datos obligatorios: sin número, banco, emisión o pago responde VALIDATION_ERROR en ese dato del cheque y no registra nada")
    void datosObligatorios() {
        Map<String, String> missing = Map.of(
                "check.number", "{\"bank\": \"Banco Nación\", \"issueDate\": \"" + today.minusDays(5)
                        + "\", \"dueDate\": \"" + today.plusDays(10) + "\"}",
                "check.bank", "{\"number\": \"44178230\", \"issueDate\": \"" + today.minusDays(5)
                        + "\", \"dueDate\": \"" + today.plusDays(10) + "\"}",
                "check.issueDate", "{\"number\": \"44178230\", \"bank\": \"Banco Nación\", \"dueDate\": \""
                        + today.plusDays(10) + "\"}",
                "check.dueDate", "{\"number\": \"44178230\", \"bank\": \"Banco Nación\", \"issueDate\": \""
                        + today.minusDays(5) + "\"}");

        missing.forEach((field, check) -> {
            HttpResponse<String> response = income("45000", wallet, cheque, check);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(field).contains(field);
        });
        assertThat(count("cash_transactions")).isZero();
        assertThat(count("checks")).isZero();
    }

    @Test
    @DisplayName("Fechas coherentes: una fecha de pago anterior a la de emisión responde CHECK_DUE_BEFORE_ISSUE y no registra nada")
    void fechasCoherentes() {
        HttpResponse<String> response = income("45000", wallet, cheque,
                check("44178230", "Banco Nación", today.minusDays(5), today.minusDays(6)));

        Errors.verify(response, 400, "CHECK_DUE_BEFORE_ISSUE");
        assertThat(count("cash_transactions")).isZero();
        assertThat(count("checks")).isZero();
    }

    @Test
    @DisplayName("Cheque vencido: con fecha de pago de hace 31 días responde CHECK_EXPIRED con esa fecha y no registra nada")
    void chequeVencido() {
        LocalDate due = today.minusDays(31);

        HttpResponse<String> response = income("45000", wallet, cheque,
                check("44178230", "Banco Nación", due.minusDays(10), due));

        Errors.verify(response, 400, "CHECK_EXPIRED");
        assertThat((String) JsonPath.read(response.body(), "$.details.dueDate")).isEqualTo(due.toString());
        assertThat(count("cash_transactions")).isZero();
        assertThat(count("checks")).isZero();
    }

    @Test
    @DisplayName("Cheque al día: con fecha de pago de hoy o de hace 30 días se registra")
    void chequeAlDia() {
        HttpResponse<String> dueToday = income("1000", wallet, cheque,
                check("1001", "Banco Nación", today.minusDays(10), today));
        HttpResponse<String> thirtyDaysAgo = income("1000", wallet, cheque,
                check("1002", "Banco Nación", today.minusDays(40), today.minusDays(30)));

        assertThat(dueToday.statusCode()).as(dueToday.body()).isEqualTo(201);
        assertThat(thirtyDaysAgo.statusCode()).as(thirtyDaysAgo.body()).isEqualTo(201);
        assertThat(count("checks")).isEqualTo(2);
    }

    @Test
    @DisplayName("Librador opcional: con librador y CUIT quedan registrados; sin ellos se registra igual; un CUIT inválido responde VALIDATION_ERROR")
    void libradorOpcional() {
        String withIssuer = "{\"number\": \"1001\", \"bank\": \"Banco Nación\", \"issueDate\": \"" + today.minusDays(5)
                + "\", \"dueDate\": \"" + today.plusDays(10) + "\", \"issuerName\": \"Rodrigo Sosa Bianchi\", "
                + "\"issuerTaxId\": \"20-28456123-4\"}";
        HttpResponse<String> response = income("1000", wallet, cheque, withIssuer);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        Map<String, Object> row = checkOf(((Number) JsonPath.read(response.body(), "$.id")).longValue());
        assertThat(row.get("issuer_name")).isEqualTo("Rodrigo Sosa Bianchi");
        assertThat(((String) row.get("issuer_tax_id")).replace("-", "")).isEqualTo("20284561234");

        HttpResponse<String> without = income("1000", wallet, cheque, check("1002", "Banco Nación"));
        assertThat(without.statusCode()).as(without.body()).isEqualTo(201);
        Map<String, Object> other = checkOf(((Number) JsonPath.read(without.body(), "$.id")).longValue());
        assertThat(other.get("issuer_name")).isNull();
        assertThat(other.get("issuer_tax_id")).isNull();

        String badTaxId = "{\"number\": \"1003\", \"bank\": \"Banco Nación\", \"issueDate\": \"" + today.minusDays(5)
                + "\", \"dueDate\": \"" + today.plusDays(10) + "\", \"issuerTaxId\": \"20-123\"}";
        HttpResponse<String> invalid = income("1000", wallet, cheque, badTaxId);
        Errors.verify(invalid, 400, "VALIDATION_ERROR");
        assertThat(fields(invalid)).contains("check.issuerTaxId");
    }

    @Test
    @DisplayName("Cheque electrónico: marcado como electrónico queda registrado así; sin marcar, no")
    void chequeElectronico() {
        String electronic = "{\"number\": \"1001\", \"bank\": \"Banco Nación\", \"issueDate\": \"" + today.minusDays(5)
                + "\", \"dueDate\": \"" + today.plusDays(10) + "\", \"isElectronic\": true}";

        HttpResponse<String> marked = income("1000", wallet, cheque, electronic);
        HttpResponse<String> unmarked = income("1000", wallet, cheque, check("1002", "Banco Nación"));

        assertThat(marked.statusCode()).as(marked.body()).isEqualTo(201);
        assertThat(unmarked.statusCode()).as(unmarked.body()).isEqualTo(201);
        assertThat(checkOf(((Number) JsonPath.read(marked.body(), "$.id")).longValue()).get("is_electronic"))
                .isEqualTo(true);
        assertThat(checkOf(((Number) JsonPath.read(unmarked.body(), "$.id")).longValue()).get("is_electronic"))
                .isEqualTo(false);
    }

    @Test
    @DisplayName("Cheque repetido: mismo banco y número que otro recibido vigente responde DUPLICATE_CHECK; si el otro está anulado, se registra")
    void chequeRepetido() {
        existingCheck("44178230", "Banco Nación", "IN_PORTFOLIO");
        existingCheck("55001234", "Banco Provincia", "CANCELLED");

        HttpResponse<String> duplicate = income("45000", wallet, cheque, check("44178230", "Banco Nación"));
        Errors.verify(duplicate, 409, "DUPLICATE_CHECK");

        HttpResponse<String> afterCancelled = income("45000", wallet, cheque, check("55001234", "Banco Provincia"));
        assertThat(afterCancelled.statusCode()).as(afterCancelled.body()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Un cheque por ingreso
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Importe del cheque: el cheque queda por el importe del ingreso y la respuesta lo trae")
    void importeDelCheque() {
        HttpResponse<String> response = income("18750.25", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.check.amount").toString()))
                .isEqualByComparingTo("18750.25");
        long income = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat((BigDecimal) checkOf(income).get("amount")).isEqualByComparingTo("18750.25");
    }

    // ------------------------------------------------------------------
    //  Cómo queda y lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("En cartera: el cheque queda en cartera, en la respuesta y en la base, y el ingreso queda en la cuenta de cartera")
    void enCartera() {
        HttpResponse<String> response = income("45000", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.check.status")).isEqualTo("IN_PORTFOLIO");
        long income = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(checkOf(income).get("status")).isEqualTo("IN_PORTFOLIO");
        assertThat(jdbc.queryForObject("SELECT financial_account_id FROM cash_transactions WHERE id = ?", Long.class,
                income)).isEqualTo(wallet);
    }

    @Test
    @DisplayName("De dónde vino: el cheque queda asociado al ingreso y a ningún cobro ni otro movimiento")
    void deDondeVino() {
        HttpResponse<String> response = income("45000", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long income = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = checkOf(income);
        assertThat(((Number) row.get("received_cash_transaction_id")).longValue()).isEqualTo(income);
        assertThat(row.get("payment_id")).isNull();
        assertThat(row.get("spent_cash_transaction_id")).isNull();
        assertThat(row.get("deposit_transfer_id")).isNull();
    }

    @Test
    @DisplayName("No se deposita: registrar el ingreso con cheque no crea ninguna transferencia entre cuentas")
    void noSeDeposita() {
        HttpResponse<String> response = income("45000", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(count("account_transfers")).isZero();
    }

    @Test
    @DisplayName("Atomicidad: si el cheque no se puede registrar, tampoco queda el ingreso")
    void atomicidad() {
        existingCheck("44178230", "Banco Nación", "IN_PORTFOLIO");
        int transactionsBefore = count("cash_transactions");
        int checksBefore = count("checks");

        HttpResponse<String> response = income("45000", wallet, cheque, check("44178230", "Banco Nación"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
        assertThat(count("cash_transactions")).isEqualTo(transactionsBefore);
        assertThat(count("checks")).isEqualTo(checksBefore);
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría, administrador y contador: pueden registrarlo; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        int number = 5000;
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            HttpResponse<String> response = income(loggedIn(email), "1000", wallet, cheque,
                    check(String.valueOf(number++), "Banco Nación"));
            assertThat(response.statusCode()).as(role + " " + response.body()).isEqualTo(201);
        }
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(income(loggedIn(email), "1000", wallet, cheque, check(String.valueOf(number++), "Banco Nación")),
                    403, "FORBIDDEN");
        }
        assertThat(count("checks")).isEqualTo(2);
    }

    @Test
    @DisplayName("Gasto con cheque: un gasto con cheque sigue respondiendo VALIDATION_ERROR en check")
    void gastoConCheque() {
        String body = "{\"direction\": \"EXPENSE\", \"date\": \"" + today + "\", \"description\": \"Compra de pintura\", "
                + "\"amount\": 45000, \"resultAccountId\": " + expenses + ", \"financialAccountId\": " + wallet
                + ", \"paymentMethodId\": " + cheque + ", \"thirdPartyName\": \"Pinturería Centro\", \"check\": "
                + check("44178230", "Banco Nación") + "}";

        HttpResponse<String> response = staff.post(URL, body);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("check");
        assertThat(count("checks")).isZero();
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no registra nada")
    void sinSesion() {
        Errors.verify(income(new Client(port), "45000", wallet, cheque, check("44178230", "Banco Nación")), 401,
                "UNAUTHENTICATED");
        assertThat(count("cash_transactions")).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private HttpResponse<String> income(String amount, long financialAccount, long method, String check) {
        return income(staff, amount, financialAccount, method, check);
    }

    /** Un ingreso vario a Donaciones de la «Liga Amateur Sur»; {@code check} va ya escrito como JSON o null. */
    private HttpResponse<String> income(Client client, String amount, long financialAccount, long method, String check) {
        return client.post(URL, "{\"direction\": \"INCOME\", \"date\": \"" + today + "\", \"description\": "
                + "\"Donación para el torneo\", \"amount\": " + amount + ", \"resultAccountId\": " + donations
                + ", \"financialAccountId\": " + financialAccount + ", \"paymentMethodId\": " + method
                + ", \"thirdPartyName\": \"Liga Amateur Sur\", \"check\": " + check + "}");
    }

    /** Un cheque emitido hace 5 días y con pago dentro de 10, sin librador. */
    private String check(String number, String bank) {
        return check(number, bank, today.minusDays(5), today.plusDays(10));
    }

    private static String check(String number, String bank, LocalDate issue, LocalDate due) {
        return "{\"number\": \"" + number + "\", \"bank\": \"" + bank + "\", \"issueDate\": \"" + issue
                + "\", \"dueDate\": \"" + due + "\"}";
    }

    private static List<String> fields(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.fields");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private Map<String, Object> checkOf(long income) {
        return jdbc.queryForMap("SELECT direction::text AS direction, check_number, bank_name, amount, issue_date, "
                + "due_date, is_electronic, issuer_name, issuer_tax_id, status::text AS status, payment_id, "
                + "received_cash_transaction_id, spent_cash_transaction_id, deposit_transfer_id "
                + "FROM checks WHERE received_cash_transaction_id = ?", income);
    }

    /** Un cheque recibido que ya existe, por otro ingreso vario en efectivo de la semana pasada. */
    private void existingCheck(String number, String bank, String status) {
        long income = jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, "
                + "financial_account_id, payment_method_id, transaction_date, description, total_amount, "
                + "third_party_name, created_by_user_id) VALUES ('INCOME', ?, ?, ?, ?, 'Ingreso anterior', 1000, "
                + "'Otro', ?) RETURNING id", Long.class, donations, wallet, cheque, Date.valueOf(today.minusDays(7)),
                staffUser);
        jdbc.update("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "received_cash_transaction_id, status, cancelled_reason) VALUES ('RECEIVED', ?, ?, 1000, ?, ?, ?, "
                + "?::check_status, ?)", number, bank, Date.valueOf(today.minusDays(10)), Date.valueOf(today.plusDays(5)),
                income, status, status.equals("CANCELLED") ? "Error de carga" : null);
    }

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type, accountId);
    }

    private long paymentMethod(String code, String name, String accountType) {
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, true) RETURNING id", Long.class, code, name, accountType);
    }
}
