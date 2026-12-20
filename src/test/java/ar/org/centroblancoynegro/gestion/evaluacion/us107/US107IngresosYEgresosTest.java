package ar.org.centroblancoynegro.gestion.evaluacion.us107;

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
 * Tests ocultos de la US-107 · Ver ingresos y egresos por cuenta de un período.
 *
 * Son de caja negra: preparan los movimientos con SQL directo (cobros con sus
 * cargos, gastos e ingresos varios, transferencias) y consultan solo por HTTP.
 * Casi todos los casos usan julio de 2026; los del período por defecto usan la
 * fecha de hoy del club.
 * Que el calendario no deje elegir un rango invertido, los bloques vacíos que
 * no se muestran y el mensaje de «no hay movimientos» son de la pantalla y van
 * en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-107 · Ver ingresos y egresos por cuenta de un período")
class US107IngresosYEgresosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/reports/income-expense";

    private static final String JULY = "?from=2026-07-01&to=2026-07-31";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada. */
    Client accountant;

    LocalDate today;

    /** Rubro de recursos (no imputable) y sus cuentas. */
    long incomeParent;

    long fees;

    long football;

    long rentals;

    /** Rubro de gastos (no imputable) y sus cuentas. */
    long expenseParent;

    long salaries;

    long power;

    long box;

    long bank;

    long cash;

    long category;

    long member;

    long concept;

    int nextNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, pagos, movimientos, transferencias).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        accountant = loggedIn("contador@gmail.com");
        nextNumber = 1;

        incomeParent = account(null, "4.1", "Recursos", "INCOME", false);
        fees = account(incomeParent, "4.1.1.01.001", "Cuotas sociales", "INCOME", true);
        football = account(incomeParent, "4.1.2.01.001", "Fútbol mayor", "INCOME", true);
        rentals = account(incomeParent, "4.1.3.01.001", "Alquiler de salón", "INCOME", true);
        expenseParent = account(null, "5.1", "Gastos", "EXPENSE", false);
        salaries = account(expenseParent, "5.1.1.01.001", "Sueldos", "EXPENSE", true);
        power = account(expenseParent, "5.1.2.01.001", "Energía eléctrica", "EXPENSE", true);

        box = financialAccount("CAJA", "Caja", "CASH", account(null, "1.1.1.01.001", "Caja", "ASSET", true));
        bank = financialAccount("BCO", "Banco Nación", "BANK", account(null, "1.1.2.01.001", "Banco", "ASSET", true));
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);

        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, fees);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", Long.class, fees);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Juana', 'Peralta') "
                + "RETURNING id", Long.class);
        member = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1070, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                category);
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Período por defecto: sin fechas va del primer al último día del mes en curso")
    void periodoPorDefecto() {
        YearMonth current = YearMonth.from(today);
        pay(today, charge(fees, current, "8500"));
        pay(current.atDay(1).minusDays(1), charge(fees, current.minusMonths(1), "8500"));

        String body = accountant.get(URL).body();

        assertThat((String) JsonPath.read(body, "$.from")).isEqualTo(current.atDay(1).toString());
        assertThat((String) JsonPath.read(body, "$.to")).isEqualTo(current.atEndOfMonth().toString());
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Recursos y gastos: dos bloques, cada cuenta con su número, nombre e importe del período")
    void recursosYGastos() {
        pay(LocalDate.of(2026, 7, 10), charge(fees, YearMonth.of(2026, 7), "8500"));
        expense(LocalDate.of(2026, 7, 12), salaries, "300000");

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id")).containsExactly((int) fees);
        assertThat((String) JsonPath.read(body, "$.income[0].account.numberCode")).isEqualTo("4.1.1.01.001");
        assertThat((String) JsonPath.read(body, "$.income[0].account.name")).isEqualTo("Cuotas sociales");
        assertThat(amount(body, "$.income[0].amount")).isEqualByComparingTo("8500");
        assertThat((List<Integer>) JsonPath.read(body, "$.expenses[*].account.id")).containsExactly((int) salaries);
        assertThat((String) JsonPath.read(body, "$.expenses[0].account.name")).isEqualTo("Sueldos");
        assertThat(amount(body, "$.expenses[0].amount")).isEqualByComparingTo("300000");
    }

    @Test
    @DisplayName("Orden: en cada bloque, las cuentas por número de cuenta")
    void orden() {
        income(LocalDate.of(2026, 7, 3), rentals, "50000");
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        pay(LocalDate.of(2026, 7, 5), charge(football, YearMonth.of(2026, 7), "12000"));
        expense(LocalDate.of(2026, 7, 6), power, "40000");
        expense(LocalDate.of(2026, 7, 7), salaries, "300000");

        String body = accountant.get(URL + JULY).body();

        assertThat((List<String>) JsonPath.read(body, "$.income[*].account.numberCode"))
                .containsExactly("4.1.1.01.001", "4.1.2.01.001", "4.1.3.01.001");
        assertThat((List<String>) JsonPath.read(body, "$.expenses[*].account.numberCode"))
                .containsExactly("5.1.1.01.001", "5.1.2.01.001");
    }

    @Test
    @DisplayName("Sin subtotales por rubro: solo vienen cuentas imputables, ninguna fila por el rubro que las agrupa")
    void sinSubtotalesPorRubro() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        pay(LocalDate.of(2026, 7, 5), charge(football, YearMonth.of(2026, 7), "12000"));
        expense(LocalDate.of(2026, 7, 6), power, "40000");

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id"))
                .containsExactly((int) fees, (int) football).doesNotContain((int) incomeParent);
        assertThat((List<Integer>) JsonPath.read(body, "$.expenses[*].account.id"))
                .containsExactly((int) power).doesNotContain((int) expenseParent);
    }

    @Test
    @DisplayName("Solo cuentas con movimientos: una cuenta sin movimientos en el período no aparece")
    void soloCuentasConMovimientos() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        pay(LocalDate.of(2026, 8, 4), charge(football, YearMonth.of(2026, 8), "12000"));

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id")).containsExactly((int) fees);
        assertThat((List<Object>) JsonPath.read(body, "$.expenses")).isEmpty();
    }

    @Test
    @DisplayName("Totales y resultado: total de recursos, total de gastos y resultado = recursos − gastos")
    void totalesYResultado() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        pay(LocalDate.of(2026, 7, 5), charge(fees, YearMonth.of(2026, 7), "8500"));
        income(LocalDate.of(2026, 7, 6), rentals, "50000");
        expense(LocalDate.of(2026, 7, 7), power, "40000");
        expense(LocalDate.of(2026, 7, 8), salaries, "20000");

        String body = accountant.get(URL + JULY).body();

        assertThat(amount(body, "$.income[?(@.account.id == " + fees + ")].amount")).isEqualByComparingTo("17000");
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("67000");
        assertThat(amount(body, "$.totalExpenses")).isEqualByComparingTo("60000");
        assertThat(amount(body, "$.result")).isEqualByComparingTo("7000");
    }

    @Test
    @DisplayName("Resultado negativo: si los gastos superan a los recursos, el resultado es negativo")
    void resultadoNegativo() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        expense(LocalDate.of(2026, 7, 7), salaries, "300000");

        assertThat(amount(accountant.get(URL + JULY).body(), "$.result")).isEqualByComparingTo("-291500");
    }

    // ------------------------------------------------------------------
    //  Qué suma y qué no
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Recibo de varios conceptos: cada cargo de un mismo recibo suma en su propia cuenta")
    void reciboDeVariosConceptos() {
        long a = charge(fees, YearMonth.of(2026, 7), "8500");
        long b = charge(football, YearMonth.of(2026, 7), "12000");
        pay(LocalDate.of(2026, 7, 10), a, b);

        String body = accountant.get(URL + JULY).body();

        assertThat(amount(body, "$.income[?(@.account.id == " + fees + ")].amount")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.income[?(@.account.id == " + football + ")].amount")).isEqualByComparingTo("12000");
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("20500");
    }

    @Test
    @DisplayName("Lo percibido: una cuota de marzo cobrada en julio suma en julio; una de julio cobrada en agosto, no")
    void loPercibido() {
        pay(LocalDate.of(2026, 7, 10), charge(fees, YearMonth.of(2026, 3), "8000"));
        pay(LocalDate.of(2026, 8, 2), charge(fees, YearMonth.of(2026, 7), "8500"));

        assertThat(amount(accountant.get(URL + JULY).body(), "$.totalIncome")).isEqualByComparingTo("8000");
        assertThat(amount(accountant.get(URL + "?from=2026-03-01&to=2026-03-31").body(), "$.totalIncome"))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Anulados: un cobro, un gasto y un ingreso vario anulados no suman en ninguna cuenta ni total")
    void anulados() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        long voidedCharge = charge(football, YearMonth.of(2026, 7), "12000");
        long voidedPayment = pay(LocalDate.of(2026, 7, 5), voidedCharge);
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE id = ?", voidedCharge);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = paid_on, cancelled_reason = 'Error' "
                + "WHERE id = ?", voidedPayment);
        cancelTransaction(income(LocalDate.of(2026, 7, 6), rentals, "50000"));
        cancelTransaction(expense(LocalDate.of(2026, 7, 7), salaries, "300000"));

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id")).containsExactly((int) fees);
        assertThat((List<Object>) JsonPath.read(body, "$.expenses")).isEmpty();
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.totalExpenses")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Transferencias: una transferencia entre cuentas propias no aparece ni suma en ningún total")
    void transferencias() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        jdbc.update("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, transfer_date, "
                + "amount, description) VALUES (?, ?, DATE '2026-07-10', 100000, 'Depósito')", box, bank);

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id")).containsExactly((int) fees);
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.totalExpenses")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Cuenta desactivada: una cuenta inactiva con movimientos en el período aparece, marcada como inactiva")
    void cuentaDesactivada() {
        income(LocalDate.of(2026, 7, 6), rentals, "50000");
        jdbc.update("UPDATE accounts SET is_active = false WHERE id = ?", rentals);

        String body = accountant.get(URL + JULY).body();

        assertThat((List<Integer>) JsonPath.read(body, "$.income[*].account.id")).containsExactly((int) rentals);
        assertThat((Boolean) JsonPath.read(body, "$.income[0].account.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Elegir período y cuentas
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Elegir período: cuenta los movimientos de las dos fechas límite y ninguno de afuera")
    void elegirPeriodo() {
        pay(LocalDate.of(2026, 7, 9), charge(fees, YearMonth.of(2026, 7), "1000"));
        pay(LocalDate.of(2026, 7, 10), charge(fees, YearMonth.of(2026, 7), "2000"));
        expense(LocalDate.of(2026, 7, 20), power, "4000");
        expense(LocalDate.of(2026, 7, 21), power, "8000");

        String body = accountant.get(URL + "?from=2026-07-10&to=2026-07-20").body();

        assertThat((String) JsonPath.read(body, "$.from")).isEqualTo("2026-07-10");
        assertThat((String) JsonPath.read(body, "$.to")).isEqualTo("2026-07-20");
        assertThat(amount(body, "$.totalIncome")).isEqualByComparingTo("2000");
        assertThat(amount(body, "$.totalExpenses")).isEqualByComparingTo("4000");
    }

    @Test
    @DisplayName("Elegir cuentas: solo las elegidas, con los totales y el resultado calculados solo con ellas")
    void elegirCuentas() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        pay(LocalDate.of(2026, 7, 5), charge(football, YearMonth.of(2026, 7), "12000"));
        expense(LocalDate.of(2026, 7, 6), power, "40000");
        expense(LocalDate.of(2026, 7, 7), salaries, "300000");

        String both = accountant.get(URL + JULY + "&accountIds=" + football + "," + power).body();
        String onlyIncome = accountant.get(URL + JULY + "&accountIds=" + fees).body();

        assertThat((List<Integer>) JsonPath.read(both, "$.income[*].account.id")).containsExactly((int) football);
        assertThat((List<Integer>) JsonPath.read(both, "$.expenses[*].account.id")).containsExactly((int) power);
        assertThat(amount(both, "$.totalIncome")).isEqualByComparingTo("12000");
        assertThat(amount(both, "$.totalExpenses")).isEqualByComparingTo("40000");
        assertThat(amount(both, "$.result")).isEqualByComparingTo("-28000");
        assertThat((List<Object>) JsonPath.read(onlyIncome, "$.expenses")).isEmpty();
        assertThat(amount(onlyIncome, "$.result")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Opciones de cuentas: el contador puede pedir el plan, con las imputables de ingreso y gasto, activas e inactivas")
    void opcionesDeCuentas() {
        jdbc.update("UPDATE accounts SET is_active = false WHERE id = ?", rentals);

        HttpResponse<String> response = accountant.get("/api/accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$[?(@.isPostable == true)].id"))
                .contains((int) fees, (int) football, (int) rentals, (int) salaries, (int) power);
        assertThat((List<Boolean>) JsonPath.read(response.body(), "$[?(@.id == " + rentals + ")].isActive"))
                .containsExactly(false);
    }

    @Test
    @DisplayName("Sin resultados: sin movimientos responde 200 con las dos listas vacías y los totales en cero")
    void sinResultados() {
        pay(LocalDate.of(2026, 8, 4), charge(fees, YearMonth.of(2026, 8), "8500"));

        HttpResponse<String> response = accountant.get(URL + JULY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$.income")).isEmpty();
        assertThat((List<Object>) JsonPath.read(response.body(), "$.expenses")).isEmpty();
        assertThat(amount(response.body(), "$.totalIncome")).isEqualByComparingTo("0");
        assertThat(amount(response.body(), "$.totalExpenses")).isEqualByComparingTo("0");
        assertThat(amount(response.body(), "$.result")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Permisos, no escribe nada y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Contador, administrador y secretaría: los tres ven el reporte; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");

        assertThat(accountant.get(URL + JULY).statusCode()).isEqualTo(200);
        assertThat(loggedIn("secretaria@gmail.com").get(URL + JULY).statusCode()).isEqualTo(200);
        assertThat(loggedIn("admin@gmail.com").get(URL + JULY).statusCode()).isEqualTo(200);
        Errors.verify(loggedIn("portero@gmail.com").get(URL + JULY), 403, "FORBIDDEN");
        Errors.verify(loggedIn("cobrador@gmail.com").get(URL + JULY), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("Consultar no modifica: después de varias consultas, cobros, cargos y movimientos quedan iguales")
    void consultarNoModifica() {
        pay(LocalDate.of(2026, 7, 4), charge(fees, YearMonth.of(2026, 7), "8500"));
        income(LocalDate.of(2026, 7, 6), rentals, "50000");
        expense(LocalDate.of(2026, 7, 7), salaries, "300000");
        String snapshot = "SELECT 'c' || id AS k, status::text AS s, amount::text AS a FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text FROM payments "
                + "UNION ALL SELECT 't' || id, status::text, total_amount::text FROM cash_transactions "
                + "UNION ALL SELECT 'x' || id, status::text, amount::text FROM account_transfers ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        accountant.get(URL);
        accountant.get(URL + JULY);
        accountant.get(URL + JULY + "&accountIds=" + fees + "," + salaries);

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
    }

    @Test
    @DisplayName("Rango invertido: desde posterior a hasta responde VALIDATION_ERROR")
    void rangoInvertido() {
        HttpResponse<String> response = accountant.get(URL + "?from=2026-07-31&to=2026-07-01");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsAnyOf("from", "to");
    }

    @Test
    @DisplayName("Fecha inválida: una fecha que no existe responde VALIDATION_ERROR")
    void fechaInvalida() {
        HttpResponse<String> response = accountant.get(URL + "?from=2026-13-01&to=2026-07-31");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("from");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL + JULY), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static BigDecimal amount(String body, String path) {
        Object value = JsonPath.read(body, path);
        if (value instanceof List<?> list) {
            assertThat(list).as(path).hasSize(1);
            value = list.get(0);
        }
        return new BigDecimal(value.toString());
    }

    private long account(Long parentId, String numberCode, String name, String type, boolean postable) {
        return jdbc.queryForObject("INSERT INTO accounts (parent_id, number_code, name, account_type, is_postable, "
                + "is_active) VALUES (?, ?, ?, ?::account_type, ?, true) RETURNING id", Long.class, parentId,
                numberCode, name, type, postable);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                + "VALUES (?, ?, ?::financial_account_type, ?) RETURNING id", Long.class, code, name, type, accountId);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /** Un cargo esporádico pendiente del socio, imputado a la cuenta de resultado dada. */
    private long charge(long incomeAccountId, YearMonth month, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, 'Cargo', ?, ?, 'PENDING') RETURNING id", Long.class, period(month),
                member, person, concept, new BigDecimal(amount), incomeAccountId);
    }

    /** Un pago vigente en efectivo que cubre esos cargos. */
    private long pay(LocalDate paidOn, long... chargeIds) {
        String ids = java.util.Arrays.stream(chargeIds).mapToObj(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES (?, ?, ?, ?, (SELECT sum(amount) FROM charges WHERE id IN (" + ids
                + "))) RETURNING id", Long.class, "S-" + String.format("%06d", nextNumber++), cash, box,
                Date.valueOf(paidOn));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id IN (" + ids + ")", payment);
        return payment;
    }

    private long income(LocalDate date, long resultAccountId, String amount) {
        return transaction("INCOME", date, resultAccountId, amount);
    }

    private long expense(LocalDate date, long resultAccountId, String amount) {
        return transaction("EXPENSE", date, resultAccountId, amount);
    }

    private long transaction(String direction, LocalDate date, long resultAccountId, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount) "
                + "VALUES (?::transaction_direction, ?, ?, ?, ?, 'Movimiento', ?) RETURNING id", Long.class, direction,
                resultAccountId, box, cash, Date.valueOf(date), new BigDecimal(amount));
    }

    private void cancelTransaction(long id) {
        jdbc.update("UPDATE cash_transactions SET status = 'CANCELLED', cancelled_on = transaction_date, "
                + "cancelled_reason = 'Error' WHERE id = ?", id);
    }
}
