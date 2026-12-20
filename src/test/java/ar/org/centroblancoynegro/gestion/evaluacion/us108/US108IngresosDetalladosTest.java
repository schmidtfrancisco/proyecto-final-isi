package ar.org.centroblancoynegro.gestion.evaluacion.us108;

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
import java.util.ArrayList;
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
 * Tests ocultos de la US-108 · Ver los ingresos de un período, detallados.
 *
 * Son de caja negra: preparan los movimientos con SQL directo (cobros con sus
 * cargos, ingresos varios, gastos y transferencias) y consultan solo por HTTP.
 * Casi todos los casos usan julio de 2026; los del período por defecto usan la
 * fecha de hoy del club. Para seguir cada línea entre páginas, cada cargo de
 * prueba tiene una descripción única, que es el concepto de la línea.
 * Que el calendario no deje elegir un rango invertido, volver a la primera
 * página al filtrar y el mensaje de «no hay ingresos» son de la pantalla y van
 * en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-108 · Ver los ingresos de un período, detallados")
class US108IngresosDetalladosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/reports/income-detail";

    private static final String JULY = "?from=2026-07-01&to=2026-07-31";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada. */
    Client accountant;

    LocalDate today;

    long fees;

    long football;

    long rentals;

    long salaries;

    long box;

    long bank;

    long wallet;

    long cash;

    long concept;

    long member;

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

        long incomeParent = account(null, "4.1", "Recursos", "INCOME", false);
        fees = account(incomeParent, "4.1.1.01.001", "Cuotas sociales", "INCOME", true);
        football = account(incomeParent, "4.1.2.01.001", "Fútbol mayor", "INCOME", true);
        rentals = account(incomeParent, "4.1.3.01.001", "Alquiler de salón", "INCOME", true);
        salaries = account(null, "5.1.1.01.001", "Sueldos", "EXPENSE", true);

        box = financialAccount("CAJA", "Caja sede", "CASH", account(null, "1.1.1.01.001", "Caja", "ASSET", true));
        bank = financialAccount("BCO", "Banco Provincia", "BANK",
                account(null, "1.1.2.01.001", "Banco", "ASSET", true));
        wallet = financialAccount("MP", "Mercado Pago", "BANK",
                account(null, "1.1.2.01.002", "Mercado Pago", "ASSET", true));
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);

        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, fees);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", Long.class, fees);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Juana', 'Peralta') "
                + "RETURNING id", Long.class);
        member = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1080, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                category);
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Período por defecto: sin fechas va del primer al último día del mes en curso")
    void periodoPorDefecto() {
        YearMonth current = YearMonth.from(today);
        pay(today, box, charge(fees, current, "Cuota - este mes", "8500"));
        pay(current.atDay(1).minusDays(1), box, charge(fees, current.minusMonths(1), "Cuota - mes pasado", "8500"));

        String body = accountant.get(URL).body();

        assertThat((String) JsonPath.read(body, "$.from")).isEqualTo(current.atDay(1).toString());
        assertThat((String) JsonPath.read(body, "$.to")).isEqualTo(current.atEndOfMonth().toString());
        assertThat(concepts(body)).containsExactly("Cuota - este mes");
    }

    @Test
    @DisplayName("Detalle de cada línea: fecha, concepto, cuenta del plan, cuenta financiera, recibo e importe")
    void detalleDeCadaLinea() {
        pay(LocalDate.of(2026, 7, 10), bank, charge(football, YearMonth.of(2026, 7), "Fútbol mayor - Julio 2026",
                "12000"));

        String body = accountant.get(URL + JULY).body();

        assertThat((String) JsonPath.read(body, "$.items[0].date")).isEqualTo("2026-07-10");
        assertThat((String) JsonPath.read(body, "$.items[0].concept")).isEqualTo("Fútbol mayor - Julio 2026");
        assertThat(((Number) JsonPath.read(body, "$.items[0].account.id")).longValue()).isEqualTo(football);
        assertThat((String) JsonPath.read(body, "$.items[0].account.numberCode")).isEqualTo("4.1.2.01.001");
        assertThat((String) JsonPath.read(body, "$.items[0].account.name")).isEqualTo("Fútbol mayor");
        assertThat(((Number) JsonPath.read(body, "$.items[0].financialAccount.id")).longValue()).isEqualTo(bank);
        assertThat((String) JsonPath.read(body, "$.items[0].financialAccount.name")).isEqualTo("Banco Provincia");
        assertThat((String) JsonPath.read(body, "$.items[0].receiptNumber")).isEqualTo("S-000001");
        assertThat(amount(body, "$.items[0].amount")).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Orden: de la más antigua a la más reciente y, en una misma fecha, por número de recibo")
    void orden() {
        // Se cargan desordenados a propósito: el recibo S-000001 es del 12, el S-000002 y el S-000003 del 05.
        pay(LocalDate.of(2026, 7, 12), box, charge(fees, YearMonth.of(2026, 7), "C", "1000"));
        pay(LocalDate.of(2026, 7, 5), box, charge(fees, YearMonth.of(2026, 7), "B", "1000"));
        pay(LocalDate.of(2026, 7, 5), box, charge(fees, YearMonth.of(2026, 7), "A", "1000"));
        income(LocalDate.of(2026, 7, 2), rentals, box, "I-000001", "Primero", "50000");

        String body = accountant.get(URL + JULY).body();

        assertThat(concepts(body)).containsExactly("Primero", "B", "A", "C");
        assertThat((List<String>) JsonPath.read(body, "$.items[*].receiptNumber"))
                .containsExactly("I-000001", "S-000002", "S-000003", "S-000001");
    }

    @Test
    @DisplayName("Sin nombre del socio: las líneas de un cobro no traen ni el socio ni a nombre de quién está el pago")
    void sinNombreDelSocio() {
        long charge = charge(fees, YearMonth.of(2026, 7), "Cuota social - Julio 2026", "8500");
        long payment = pay(LocalDate.of(2026, 7, 10), box, charge);
        jdbc.update("UPDATE payments SET payer_person_id = (SELECT person_id FROM members WHERE id = ?) WHERE id = ?",
                member, payment);

        String body = accountant.get(URL + JULY).body();

        Map<String, Object> line = JsonPath.read(body, "$.items[0]");
        assertThat(line).doesNotContainKeys("member", "payer", "payerPerson", "person", "billedTo");
        assertThat(body).doesNotContain("Peralta").doesNotContain("Juana");
    }

    @Test
    @DisplayName("Total: suma todas las líneas del período, también las que no entran en la página")
    void total() {
        lines(30, LocalDate.of(2026, 7, 10), fees, box, "1000");

        String body = accountant.get(URL + JULY + "&size=25").body();

        assertThat((List<Object>) JsonPath.read(body, "$.items")).hasSize(25);
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(30);
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("30000");
    }

    @Test
    @DisplayName("Páginas: sin page ni size viene la primera página de 25, en el orden del reporte, y el total de líneas")
    void paginas() {
        lines(30, LocalDate.of(2026, 7, 10), fees, box, "1000");

        String body = accountant.get(URL + JULY).body();

        assertThat((Integer) JsonPath.read(body, "$.page")).isZero();
        assertThat((Integer) JsonPath.read(body, "$.size")).isEqualTo(25);
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(30);
        assertThat(concepts(body)).containsExactlyElementsOf(allConcepts(JULY).subList(0, 25));
    }

    @Test
    @DisplayName("Cambiar de página: la primera y la segunda juntas son todo el reporte, sin repetir ni saltear líneas")
    void cambiarDePagina() {
        // Todas en la misma fecha, varias del mismo recibo: es donde un orden sin desempate repite o pierde líneas.
        long[] first = new long[12];
        long[] second = new long[12];
        for (int i = 0; i < 12; i++) {
            first[i] = charge(fees, YearMonth.of(2026, 7), String.format("R1-%02d", i), "100");
            second[i] = charge(football, YearMonth.of(2026, 7), String.format("R2-%02d", i), "100");
        }
        pay(LocalDate.of(2026, 7, 10), box, first);
        pay(LocalDate.of(2026, 7, 10), box, second);
        lines(6, LocalDate.of(2026, 7, 10), fees, box, "100");

        List<String> page0 = concepts(accountant.get(URL + JULY + "&page=0&size=25").body());
        List<String> page1 = concepts(accountant.get(URL + JULY + "&page=1&size=25").body());

        List<String> joined = new ArrayList<>(page0);
        joined.addAll(page1);
        assertThat(page0).hasSize(25);
        assertThat(page1).hasSize(5);
        assertThat(joined).doesNotHaveDuplicates().containsExactlyElementsOf(allConcepts(JULY));
    }

    @Test
    @DisplayName("Tamaño de página: con 50 o 100 vienen hasta esa cantidad, desde la primera línea")
    void tamanioDePagina() {
        lines(60, LocalDate.of(2026, 7, 10), fees, box, "1000");

        String fifty = accountant.get(URL + JULY + "&size=50").body();
        String hundred = accountant.get(URL + JULY + "&size=100").body();

        assertThat(concepts(fifty)).hasSize(50).containsExactlyElementsOf(concepts(hundred).subList(0, 50));
        assertThat(concepts(hundred)).hasSize(60);
    }

    @Test
    @DisplayName("Filtros con páginas: con un filtro, el total de líneas y las páginas cuentan solo las que cumplen")
    void filtrosConPaginas() {
        lines(30, LocalDate.of(2026, 7, 10), fees, box, "1000");
        lines(10, LocalDate.of(2026, 7, 11), football, bank, "2000");

        String body = accountant.get(URL + JULY + "&accountIds=" + football + "&size=25").body();

        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(10);
        assertThat((List<Object>) JsonPath.read(body, "$.items")).hasSize(10);
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("20000");
    }

    // ------------------------------------------------------------------
    //  Qué entra y qué no
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Recibo de varios conceptos: una línea por cargo, cada una con su cuenta e importe, y el mismo recibo")
    void reciboDeVariosConceptos() {
        long a = charge(fees, YearMonth.of(2026, 7), "Cuota social - Julio 2026", "8500");
        long b = charge(football, YearMonth.of(2026, 7), "Fútbol mayor - Julio 2026", "12000");
        long c = charge(rentals, YearMonth.of(2026, 7), "Alquiler de salón - Julio 2026", "30000");
        pay(LocalDate.of(2026, 7, 10), box, a, b, c);

        String body = accountant.get(URL + JULY).body();

        assertThat((List<String>) JsonPath.read(body, "$.items[*].receiptNumber"))
                .containsExactly("S-000001", "S-000001", "S-000001");
        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].account.id"))
                .containsExactlyInAnyOrder((int) fees, (int) football, (int) rentals);
        assertThat(amount(body, "$.items[?(@.account.id == " + football + ")].amount")).isEqualByComparingTo("12000");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("50500");
    }

    @Test
    @DisplayName("Lo percibido: una cuota de marzo cobrada en julio aparece en la fecha del cobro, con su mes en el concepto")
    void loPercibido() {
        pay(LocalDate.of(2026, 7, 15), box, charge(fees, YearMonth.of(2026, 3), "Cuota societaria - Activo - Marzo 2026",
                "8000"));

        String july = accountant.get(URL + JULY).body();
        String march = accountant.get(URL + "?from=2026-03-01&to=2026-03-31").body();

        assertThat((String) JsonPath.read(july, "$.items[0].date")).isEqualTo("2026-07-15");
        assertThat((String) JsonPath.read(july, "$.items[0].concept"))
                .isEqualTo("Cuota societaria - Activo - Marzo 2026");
        assertThat((List<Object>) JsonPath.read(march, "$.items")).isEmpty();
    }

    @Test
    @DisplayName("Ingresos varios: cada uno es una línea, con su recibo si lo tiene y sin recibo si no")
    void ingresosVarios() {
        income(LocalDate.of(2026, 7, 8), rentals, bank, "I-000007", "Alquiler salón - Evento 12/07", "50000");
        income(LocalDate.of(2026, 7, 9), rentals, bank, null, "Subsidio Potenciar Deporte", "200000");

        String body = accountant.get(URL + JULY).body();

        assertThat(concepts(body)).containsExactly("Alquiler salón - Evento 12/07", "Subsidio Potenciar Deporte");
        assertThat((String) JsonPath.read(body, "$.items[0].receiptNumber")).isEqualTo("I-000007");
        assertThat((Object) JsonPath.read(body, "$.items[1].receiptNumber")).isNull();
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("250000");
    }

    @Test
    @DisplayName("Anulados: las líneas de un cobro o de un ingreso vario anulados no aparecen ni suman")
    void anulados() {
        pay(LocalDate.of(2026, 7, 4), box, charge(fees, YearMonth.of(2026, 7), "Vigente", "8500"));
        long voided = charge(football, YearMonth.of(2026, 7), "Cobro anulado", "12000");
        long payment = pay(LocalDate.of(2026, 7, 5), box, voided);
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE id = ?", voided);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = paid_on, cancelled_reason = 'Error' "
                + "WHERE id = ?", payment);
        long incomeId = income(LocalDate.of(2026, 7, 6), rentals, box, "I-000001", "Ingreso anulado", "50000");
        jdbc.update("UPDATE cash_transactions SET status = 'CANCELLED', cancelled_on = transaction_date, "
                + "cancelled_reason = 'Error' WHERE id = ?", incomeId);

        String body = accountant.get(URL + JULY).body();

        assertThat(concepts(body)).containsExactly("Vigente");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Gastos y transferencias: un gasto y una transferencia entre cuentas propias no aparecen")
    void gastosYTransferencias() {
        pay(LocalDate.of(2026, 7, 4), box, charge(fees, YearMonth.of(2026, 7), "Cobro", "8500"));
        jdbc.update("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, payment_method_id, "
                + "transaction_date, description, total_amount) VALUES ('EXPENSE', ?, ?, ?, DATE '2026-07-06', "
                + "'Sueldos', 300000)", salaries, box, cash);
        jdbc.update("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, transfer_date, "
                + "amount, description) VALUES (?, ?, DATE '2026-07-10', 100000, 'Depósito')", box, bank);

        String body = accountant.get(URL + JULY).body();

        assertThat(concepts(body)).containsExactly("Cobro");
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(1);
    }

    @Test
    @DisplayName("Coincide con el reporte por cuenta: el total es el total de recursos de la US-107, con y sin cuentas elegidas")
    void coincideConElReportePorCuenta() {
        pay(LocalDate.of(2026, 7, 4), box, charge(fees, YearMonth.of(2026, 7), "a", "8500"),
                charge(football, YearMonth.of(2026, 7), "b", "12000"));
        pay(LocalDate.of(2026, 7, 9), bank, charge(fees, YearMonth.of(2026, 3), "c", "8000"));
        income(LocalDate.of(2026, 7, 8), rentals, bank, "I-000001", "d", "50000");

        for (String filter : List.of(JULY, JULY + "&accountIds=" + fees + "," + rentals)) {
            BigDecimal detail = amount(accountant.get(URL + filter).body(), "$.totalAmount");
            BigDecimal byAccount = amount(accountant.get("/api/reports/income-expense" + filter).body(),
                    "$.totalIncome");
            assertThat(detail).as(filter).isEqualByComparingTo(byAccount);
        }
    }

    // ------------------------------------------------------------------
    //  Elegir período y filtros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Elegir período: entran las líneas de las dos fechas límite y ninguna de afuera")
    void elegirPeriodo() {
        pay(LocalDate.of(2026, 7, 9), box, charge(fees, YearMonth.of(2026, 7), "del 9", "1000"));
        pay(LocalDate.of(2026, 7, 10), box, charge(fees, YearMonth.of(2026, 7), "del 10", "1000"));
        income(LocalDate.of(2026, 7, 20), rentals, box, "I-000001", "del 20", "1000");
        income(LocalDate.of(2026, 7, 21), rentals, box, "I-000002", "del 21", "1000");

        String body = accountant.get(URL + "?from=2026-07-10&to=2026-07-20").body();

        assertThat(concepts(body)).containsExactly("del 10", "del 20");
    }

    @Test
    @DisplayName("Elegir cuentas del plan: solo las líneas imputadas a las elegidas, y el total solo con ellas")
    void elegirCuentasDelPlan() {
        pay(LocalDate.of(2026, 7, 4), box, charge(fees, YearMonth.of(2026, 7), "cuota", "8500"),
                charge(football, YearMonth.of(2026, 7), "fútbol", "12000"));
        income(LocalDate.of(2026, 7, 8), rentals, bank, "I-000001", "alquiler", "50000");

        String body = accountant.get(URL + JULY + "&accountIds=" + football + "," + rentals).body();

        assertThat(concepts(body)).containsExactly("fútbol", "alquiler");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("62000");
    }

    @Test
    @DisplayName("Elegir cuentas financieras: solo las líneas que entraron en las elegidas, y el total solo con ellas")
    void elegirCuentasFinancieras() {
        pay(LocalDate.of(2026, 7, 4), box, charge(fees, YearMonth.of(2026, 7), "en caja", "8500"));
        pay(LocalDate.of(2026, 7, 5), bank, charge(fees, YearMonth.of(2026, 7), "en banco", "9000"));
        income(LocalDate.of(2026, 7, 8), rentals, wallet, "I-000001", "en billetera", "50000");

        String body = accountant.get(URL + JULY + "&financialAccountIds=" + bank + "," + wallet).body();

        assertThat(concepts(body)).containsExactly("en banco", "en billetera");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("59000");
    }

    @Test
    @DisplayName("Filtros combinados: cuenta del plan, cuenta financiera y período a la vez")
    void filtrosCombinados() {
        pay(LocalDate.of(2026, 7, 4), wallet, charge(fees, YearMonth.of(2026, 7), "cuota en billetera", "8500"),
                charge(football, YearMonth.of(2026, 7), "fútbol en billetera", "12000"));
        pay(LocalDate.of(2026, 7, 5), box, charge(fees, YearMonth.of(2026, 7), "cuota en caja", "8500"));
        pay(LocalDate.of(2026, 8, 5), wallet, charge(fees, YearMonth.of(2026, 8), "cuota en agosto", "8500"));

        String body = accountant.get(URL + JULY + "&accountIds=" + fees + "&financialAccountIds=" + wallet).body();

        assertThat(concepts(body)).containsExactly("cuota en billetera");
        assertThat(amount(body, "$.totalAmount")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Opciones de los filtros: el contador puede pedir las cuentas del plan y todas las financieras, activas e inactivas")
    void opcionesDeLosFiltros() {
        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", wallet);
        jdbc.update("UPDATE accounts SET is_active = false WHERE id = ?", rentals);

        HttpResponse<String> accounts = accountant.get("/api/accounts");
        HttpResponse<String> financial = accountant.get("/api/financial-accounts");

        assertThat(accounts.statusCode()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(accounts.body(), "$[?(@.isPostable == true)].id"))
                .contains((int) fees, (int) football, (int) rentals);
        assertThat(financial.statusCode()).isEqualTo(200);
        assertThat(financial.body()).contains("Caja sede", "Banco Provincia", "Mercado Pago");
    }

    @Test
    @DisplayName("Sin resultados: sin líneas responde 200 con la lista vacía y el total en cero")
    void sinResultados() {
        pay(LocalDate.of(2026, 8, 4), box, charge(fees, YearMonth.of(2026, 8), "agosto", "8500"));

        HttpResponse<String> response = accountant.get(URL + JULY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$.items")).isEmpty();
        assertThat((Integer) JsonPath.read(response.body(), "$.total")).isZero();
        assertThat(amount(response.body(), "$.totalAmount")).isEqualByComparingTo("0");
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
    @DisplayName("Consultar no modifica: después de filtrar y recorrer páginas, cobros, cargos e ingresos quedan iguales")
    void consultarNoModifica() {
        lines(30, LocalDate.of(2026, 7, 10), fees, box, "1000");
        income(LocalDate.of(2026, 7, 8), rentals, bank, "I-000001", "alquiler", "50000");
        String snapshot = "SELECT 'c' || id AS k, status::text AS s, amount::text AS a FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text FROM payments "
                + "UNION ALL SELECT 't' || id, status::text, total_amount::text FROM cash_transactions ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        accountant.get(URL);
        accountant.get(URL + JULY + "&page=1");
        accountant.get(URL + JULY + "&accountIds=" + rentals + "&financialAccountIds=" + bank + "&size=50");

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
    @DisplayName("Tamaño de página inválido: un size distinto de 25, 50 o 100 responde VALIDATION_ERROR en size")
    void tamanioInvalido() {
        HttpResponse<String> response = accountant.get(URL + JULY + "&size=30");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("size");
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

    private static List<String> concepts(String body) {
        return JsonPath.read(body, "$.items[*].concept");
    }

    /** Todos los conceptos del reporte en una sola página de 100, que alcanza para los datos de estos tests. */
    private List<String> allConcepts(String filter) {
        return concepts(accountant.get(URL + filter + "&size=100").body());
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

    /** Un cargo esporádico pendiente del socio, con su descripción (el concepto de la línea) y su cuenta. */
    private long charge(long incomeAccountId, YearMonth month, String description, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period(month),
                member, person, concept, description, new BigDecimal(amount), incomeAccountId);
    }

    /** Un pago vigente en efectivo, en la cuenta financiera dada, que cubre esos cargos. Recibos S-000001, S-000002… */
    private long pay(LocalDate paidOn, long financialAccountId, long... chargeIds) {
        String ids = java.util.Arrays.stream(chargeIds).mapToObj(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES (?, ?, ?, ?, (SELECT sum(amount) FROM charges WHERE id IN (" + ids
                + "))) RETURNING id", Long.class, "S-" + String.format("%06d", nextNumber++), cash, financialAccountId,
                Date.valueOf(paidOn));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id IN (" + ids + ")", payment);
        return payment;
    }

    /** Muchas líneas de un cargo cada una, todas en la misma fecha, con conceptos «L-01», «L-02»… */
    private void lines(int count, LocalDate paidOn, long incomeAccountId, long financialAccountId, String amount) {
        int start = jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class);
        for (int i = 1; i <= count; i++) {
            pay(paidOn, financialAccountId, charge(incomeAccountId, YearMonth.from(paidOn),
                    String.format("L-%03d", start + i), amount));
        }
    }

    private long income(LocalDate date, long resultAccountId, long financialAccountId, String receipt,
                        String description, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, receipt_number) "
                + "VALUES ('INCOME', ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, resultAccountId,
                financialAccountId, cash, Date.valueOf(date), description, new BigDecimal(amount), receipt);
    }
}
