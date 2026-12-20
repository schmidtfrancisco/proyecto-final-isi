package ar.org.centroblancoynegro.gestion.evaluacion.us109;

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
 * Tests ocultos de la US-109 · Ver el resumen de una cuenta financiera.
 *
 * Son de caja negra: preparan los movimientos con SQL directo (cobros con sus
 * cargos, gastos, ingresos varios, transferencias y el saldo de arranque) y
 * consultan solo por HTTP. Casi todos los casos usan julio de 2026 sobre la
 * «Caja sede»; los del período por defecto y el saldo de la cuenta usan la
 * fecha de hoy del club. Para seguir cada línea entre páginas se usa su
 * comprobante, que en estos datos es único, o su detalle si no tiene.
 * Que el calendario no deje elegir un rango invertido, volver a la primera
 * página al cambiar los filtros y el mensaje de «no hubo movimientos» son de
 * la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-109 · Ver el resumen de una cuenta financiera")
class US109ResumenCuentaFinancieraTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/reports/financial-account-statement";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada. */
    Client accountant;

    LocalDate today;

    long fees;

    long rentals;

    long services;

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

        fees = account("4.1.1.01.001", "Cuotas sociales", "INCOME");
        rentals = account("4.1.3.01.001", "Alquiler de salón", "INCOME");
        services = account("5.1.2.01.001", "Servicios", "EXPENSE");

        box = financialAccount("CAJA", "Caja sede", "CASH", account("1.1.1.01.001", "Caja", "ASSET"));
        bank = financialAccount("BCO", "Banco Provincia", "BANK", account("1.1.2.01.001", "Banco", "ASSET"));
        wallet = financialAccount("MP", "Mercado Pago", "BANK", account("1.1.2.01.002", "Mercado Pago", "ASSET"));
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);

        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, fees);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", Long.class, fees);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Juana', 'Peralta') "
                + "RETURNING id", Long.class);
        member = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1090, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                category);
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Elegir cuenta: sin cuenta financiera no hay resumen, responde VALIDATION_ERROR en financialAccountId")
    void elegirCuenta() {
        pay(LocalDate.of(2026, 7, 10), box, "8500");

        HttpResponse<String> response = accountant.get(URL + "?from=2026-07-01&to=2026-07-31");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("financialAccountId");
    }

    @Test
    @DisplayName("Período por defecto: sin fechas es el mes en curso, y lo anterior queda en el saldo inicial")
    void periodoPorDefecto() {
        YearMonth current = YearMonth.from(today);
        pay(current.atDay(1).minusDays(1), box, "3000");
        pay(today, box, "8500");

        String body = accountant.get(URL + "?financialAccountId=" + box).body();

        assertThat((String) JsonPath.read(body, "$.from")).isEqualTo(current.atDay(1).toString());
        assertThat((String) JsonPath.read(body, "$.to")).isEqualTo(current.atEndOfMonth().toString());
        assertThat(keys(body)).containsExactly("S-000002");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("3000");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("11500");
    }

    @Test
    @DisplayName("Saldos y totales: saldo inicial al día anterior a desde, entradas, salidas y saldo al cierre de hasta")
    void saldosYTotales() {
        pay(LocalDate.of(2026, 6, 10), box, "10000");
        expense(LocalDate.of(2026, 6, 30), box, "B 0001-00001", "Luz junio", "3000");
        pay(LocalDate.of(2026, 7, 1), box, "8000");
        income(LocalDate.of(2026, 7, 15), box, "I-000001", "Alquiler", "2000");
        expense(LocalDate.of(2026, 7, 31), box, "B 0001-00002", "Luz julio", "4500");
        pay(LocalDate.of(2026, 8, 1), box, "99000");

        String body = july(box);

        assertThat(((Number) JsonPath.read(body, "$.financialAccount.id")).longValue()).isEqualTo(box);
        assertThat((String) JsonPath.read(body, "$.financialAccount.name")).isEqualTo("Caja sede");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("7000");
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("10000");
        assertThat(amount(body, "$.totalOut")).isEqualByComparingTo("4500");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("12500");
    }

    @Test
    @DisplayName("Cierre de los números: saldo final = saldo inicial + entradas − salidas")
    void cierreDeLosNumeros() {
        pay(LocalDate.of(2026, 6, 20), box, "5000");
        pay(LocalDate.of(2026, 7, 3), box, "12000");
        expense(LocalDate.of(2026, 7, 8), box, "B 0001-00001", "Gas", "7300");
        transfer(LocalDate.of(2026, 7, 9), box, bank, "Depósito", "4000");
        transfer(LocalDate.of(2026, 7, 12), wallet, box, "Retiro", "1500");
        income(LocalDate.of(2026, 7, 20), box, null, "Subsidio", "25000");

        String body = july(box);

        BigDecimal expected = amount(body, "$.openingBalance").add(amount(body, "$.totalIn"))
                .subtract(amount(body, "$.totalOut"));
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo(expected).isEqualByComparingTo("32200");
    }

    @Test
    @DisplayName("Detalle de cada línea: fecha, detalle, comprobante, entrada o salida, y saldo después de la línea")
    void detalleDeCadaLinea() {
        pay(LocalDate.of(2026, 7, 3), box, "12000");
        expense(LocalDate.of(2026, 7, 8), box, "B 0003-00189", "Factura gas - Camuzzi", "7300");

        String body = july(box);

        assertThat((String) JsonPath.read(body, "$.items[0].date")).isEqualTo("2026-07-03");
        assertThat((String) JsonPath.read(body, "$.items[0].reference")).isEqualTo("S-000001");
        assertThat(amount(body, "$.items[0].amountIn")).isEqualByComparingTo("12000");
        assertThat((Object) JsonPath.read(body, "$.items[0].amountOut")).isNull();
        assertThat(amount(body, "$.items[0].balance")).isEqualByComparingTo("12000");

        assertThat((String) JsonPath.read(body, "$.items[1].date")).isEqualTo("2026-07-08");
        assertThat((String) JsonPath.read(body, "$.items[1].detail")).isEqualTo("Factura gas - Camuzzi");
        assertThat((String) JsonPath.read(body, "$.items[1].reference")).isEqualTo("B 0003-00189");
        assertThat((Object) JsonPath.read(body, "$.items[1].amountIn")).isNull();
        assertThat(amount(body, "$.items[1].amountOut")).isEqualByComparingTo("7300");
        assertThat(amount(body, "$.items[1].balance")).isEqualByComparingTo("4700");
    }

    @Test
    @DisplayName("Texto del detalle: «Cobro a socios», la descripción del gasto o ingreso, y la de la transferencia o «Transferencia»")
    void textoDelDetalle() {
        pay(LocalDate.of(2026, 7, 1), box, "8500");
        income(LocalDate.of(2026, 7, 2), box, "I-000001", "Alquiler salón - Evento", "50000");
        expense(LocalDate.of(2026, 7, 3), box, "B 0001-00001", "Factura luz", "9000");
        transfer(LocalDate.of(2026, 7, 4), box, bank, "Depósito de caja", "10000");
        jdbc.update("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, transfer_date, "
                + "amount) VALUES (?, ?, DATE '2026-07-05', 2000)", box, wallet);

        String body = july(box);

        assertThat((List<String>) JsonPath.read(body, "$.items[*].detail")).containsExactly("Cobro a socios",
                "Alquiler salón - Evento", "Factura luz", "Depósito de caja", "Transferencia");
        assertThat((String) JsonPath.read(body, "$.items[3].counterpartAccount.name")).isEqualTo("Banco Provincia");
        assertThat((String) JsonPath.read(body, "$.items[4].counterpartAccount.name")).isEqualTo("Mercado Pago");
        assertThat((Object) JsonPath.read(body, "$.items[0].counterpartAccount")).isNull();
        assertThat(body).doesNotContain("Peralta").doesNotContain("Juana");
    }

    @Test
    @DisplayName("Saldo línea por línea: cada saldo es el anterior (o el inicial) más la entrada o menos la salida")
    void saldoLineaPorLinea() {
        pay(LocalDate.of(2026, 6, 15), box, "20000");
        pay(LocalDate.of(2026, 7, 2), box, "8500");
        expense(LocalDate.of(2026, 7, 5), box, "B 0001-00001", "Gas", "30000");
        transfer(LocalDate.of(2026, 7, 7), bank, box, "Retiro", "15000");
        income(LocalDate.of(2026, 7, 9), box, "I-000001", "Alquiler", "4000");
        transfer(LocalDate.of(2026, 7, 20), box, bank, "Depósito", "6000");

        String body = july(box);

        assertThat(balances(body)).containsExactly(new BigDecimal("28500"), new BigDecimal("-1500"),
                new BigDecimal("13500"), new BigDecimal("17500"), new BigDecimal("11500"));
        assertRunningBalances(body, amount(body, "$.openingBalance"));
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("11500");
    }

    @Test
    @DisplayName("Orden: de la más antigua a la más reciente y, en una misma fecha, primero las entradas")
    void orden() {
        // Se cargan desordenados a propósito: en el 10, las salidas se cargan antes que las entradas.
        expense(LocalDate.of(2026, 7, 10), box, "B 0001-00001", "Salida del 10", "1000");
        transfer(LocalDate.of(2026, 7, 10), box, bank, "Transferencia del 10", "500");
        pay(LocalDate.of(2026, 7, 10), box, "2000");
        income(LocalDate.of(2026, 7, 10), box, "I-000001", "Entrada del 10", "3000");
        expense(LocalDate.of(2026, 7, 3), box, "B 0001-00002", "Salida del 3", "100");
        pay(LocalDate.of(2026, 7, 25), box, "700");

        String body = july(box);

        List<String> keys = keys(body);
        assertThat(keys.get(0)).isEqualTo("B 0001-00002");
        assertThat(keys.subList(1, 3)).containsExactlyInAnyOrder("S-000001", "I-000001");
        assertThat(keys.subList(3, 5)).containsExactlyInAnyOrder("B 0001-00001", "Transferencia del 10");
        assertThat(keys.get(5)).isEqualTo("S-000002");
        assertRunningBalances(body, BigDecimal.ZERO);
    }

    @Test
    @DisplayName("Sin movimientos: 200 sin líneas, entradas y salidas en cero y el saldo inicial igual al final")
    void sinMovimientos() {
        pay(LocalDate.of(2026, 6, 10), box, "5000");
        pay(LocalDate.of(2026, 8, 10), box, "9000");

        HttpResponse<String> response = accountant.get(URL + july() + "&financialAccountId=" + box);

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat((List<Object>) JsonPath.read(body, "$.items")).isEmpty();
        assertThat((Integer) JsonPath.read(body, "$.total")).isZero();
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.totalOut")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("5000");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("5000");
    }

    // ------------------------------------------------------------------
    //  Qué entra y qué no
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Un recibo, una línea: un recibo de tres cargos es una sola entrada por el total, con su número")
    void unReciboUnaLinea() {
        pay(LocalDate.of(2026, 7, 10), box, "8500", "12000", "30000");

        String body = july(box);

        assertThat((List<Object>) JsonPath.read(body, "$.items")).hasSize(1);
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(1);
        assertThat((String) JsonPath.read(body, "$.items[0].reference")).isEqualTo("S-000001");
        assertThat(amount(body, "$.items[0].amountIn")).isEqualByComparingTo("50500");
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("50500");
    }

    @Test
    @DisplayName("Gastos e ingresos varios: el gasto con el comprobante del proveedor, el ingreso con su recibo o sin comprobante")
    void gastosEIngresosVarios() {
        expense(LocalDate.of(2026, 7, 5), box, "B 0012-04455", "EDES palacio", "315000");
        income(LocalDate.of(2026, 7, 6), box, "I-000007", "Alquiler salón", "50000");
        income(LocalDate.of(2026, 7, 7), box, null, "Subsidio Potenciar Deporte", "500000");
        expense(LocalDate.of(2026, 7, 8), box, null, "Gastos bancarios", "28500");

        String body = july(box);

        assertThat((List<String>) JsonPath.read(body, "$.items[*].detail")).containsExactly("EDES palacio",
                "Alquiler salón", "Subsidio Potenciar Deporte", "Gastos bancarios");
        assertThat((String) JsonPath.read(body, "$.items[0].reference")).isEqualTo("B 0012-04455");
        assertThat(amount(body, "$.items[0].amountOut")).isEqualByComparingTo("315000");
        assertThat((String) JsonPath.read(body, "$.items[1].reference")).isEqualTo("I-000007");
        assertThat(amount(body, "$.items[1].amountIn")).isEqualByComparingTo("50000");
        assertThat((Object) JsonPath.read(body, "$.items[2].reference")).isNull();
        assertThat((Object) JsonPath.read(body, "$.items[3].reference")).isNull();
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("550000");
        assertThat(amount(body, "$.totalOut")).isEqualByComparingTo("343500");
    }

    @Test
    @DisplayName("Transferencias: sale como salida de una cuenta y entra como entrada en la otra, cada una con la otra cuenta")
    void transferencias() {
        transfer(LocalDate.of(2026, 7, 7), box, bank, "Depósito de caja", "850000");

        String fromBox = july(box);
        String toBank = july(bank);

        assertThat(amount(fromBox, "$.items[0].amountOut")).isEqualByComparingTo("850000");
        assertThat((Object) JsonPath.read(fromBox, "$.items[0].amountIn")).isNull();
        assertThat(((Number) JsonPath.read(fromBox, "$.items[0].counterpartAccount.id")).longValue()).isEqualTo(bank);
        assertThat((String) JsonPath.read(fromBox, "$.items[0].counterpartAccount.name")).isEqualTo("Banco Provincia");

        assertThat(amount(toBank, "$.items[0].amountIn")).isEqualByComparingTo("850000");
        assertThat((Object) JsonPath.read(toBank, "$.items[0].amountOut")).isNull();
        assertThat(((Number) JsonPath.read(toBank, "$.items[0].counterpartAccount.id")).longValue()).isEqualTo(box);
        assertThat((String) JsonPath.read(toBank, "$.items[0].counterpartAccount.name")).isEqualTo("Caja sede");
    }

    @Test
    @DisplayName("Anulados: cobros, gastos, ingresos varios y transferencias anulados no aparecen ni cambian ningún saldo")
    void anulados() {
        pay(LocalDate.of(2026, 7, 4), box, "8500");
        cancelPayment(pay(LocalDate.of(2026, 6, 20), box, "1000"));
        cancelPayment(pay(LocalDate.of(2026, 7, 5), box, "12000"));
        cancel("cash_transactions", expense(LocalDate.of(2026, 7, 6), box, "B 0001-00001", "Gasto anulado", "3000"));
        cancel("cash_transactions", income(LocalDate.of(2026, 7, 7), box, "I-000001", "Ingreso anulado", "4000"));
        cancel("account_transfers", transfer(LocalDate.of(2026, 7, 8), box, bank, "Transferencia anulada", "5000"));

        String body = july(box);

        assertThat(keys(body)).containsExactly("S-000001");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.totalOut")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.items[0].balance")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Otras cuentas: los movimientos de otra cuenta financiera no aparecen ni cuentan en sus saldos")
    void otrasCuentas() {
        pay(LocalDate.of(2026, 7, 4), box, "8500");
        pay(LocalDate.of(2026, 6, 4), bank, "1000");
        pay(LocalDate.of(2026, 7, 5), bank, "9000");
        expense(LocalDate.of(2026, 7, 6), wallet, "B 0001-00001", "Gasto en Mercado Pago", "3000");
        transfer(LocalDate.of(2026, 7, 8), bank, wallet, "Entre banco y billetera", "5000");

        String body = july(box);

        assertThat(keys(body)).containsExactly("S-000001");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("8500");
    }

    // ------------------------------------------------------------------
    //  Saldo de arranque
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Saldo de arranque antes del período: el saldo inicial lo incluye, y no aparece como línea")
    void saldoDeArranqueAntesDelPeriodo() {
        opening(box, "100000", LocalDate.of(2026, 6, 15));
        pay(LocalDate.of(2026, 6, 20), box, "5000");
        pay(LocalDate.of(2026, 7, 4), box, "8500");

        String body = july(box);

        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("105000");
        assertThat(keys(body)).containsExactly("S-000002");
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("8500");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("113500");
    }

    @Test
    @DisplayName("Saldo de arranque dentro del período: es la primera línea de su día, entrada o salida si es negativo, y cuenta en el total")
    void saldoDeArranqueDentroDelPeriodo() {
        opening(box, "100000", LocalDate.of(2026, 7, 10));
        pay(LocalDate.of(2026, 7, 4), box, "8500");
        pay(LocalDate.of(2026, 7, 10), box, "2000");
        opening(bank, "-20000", LocalDate.of(2026, 7, 1));
        pay(LocalDate.of(2026, 7, 1), bank, "3000");

        String boxBody = july(box);
        assertThat(keys(boxBody)).containsExactly("S-000001", "Saldo de arranque", "S-000002");
        assertThat((String) JsonPath.read(boxBody, "$.items[1].date")).isEqualTo("2026-07-10");
        assertThat((Object) JsonPath.read(boxBody, "$.items[1].reference")).isNull();
        assertThat(amount(boxBody, "$.items[1].amountIn")).isEqualByComparingTo("100000");
        assertThat(amount(boxBody, "$.items[1].balance")).isEqualByComparingTo("108500");
        assertThat(amount(boxBody, "$.openingBalance")).isEqualByComparingTo("0");
        assertThat(amount(boxBody, "$.totalIn")).isEqualByComparingTo("110500");
        assertThat(amount(boxBody, "$.closingBalance")).isEqualByComparingTo("110500");

        // El arranque es justo la fecha desde y es negativo: va primero aunque sea una salida.
        String bankBody = july(bank);
        assertThat(keys(bankBody)).containsExactly("Saldo de arranque", "S-000003");
        assertThat(amount(bankBody, "$.items[0].amountOut")).isEqualByComparingTo("20000");
        assertThat((Object) JsonPath.read(bankBody, "$.items[0].amountIn")).isNull();
        assertThat(amount(bankBody, "$.openingBalance")).isEqualByComparingTo("0");
        assertThat(amount(bankBody, "$.totalOut")).isEqualByComparingTo("20000");
        assertThat(amount(bankBody, "$.closingBalance")).isEqualByComparingTo("-17000");
        assertRunningBalances(bankBody, BigDecimal.ZERO);
    }

    @Test
    @DisplayName("Período anterior al arranque: el saldo de arranque no cuenta ni en el saldo inicial ni en el final")
    void periodoAnteriorAlArranque() {
        opening(box, "100000", LocalDate.of(2026, 8, 1));
        pay(LocalDate.of(2026, 7, 4), box, "8500");

        String body = july(box);

        assertThat(keys(body)).containsExactly("S-000001");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Coincide con el saldo de la cuenta: con hasta = hoy, el saldo final es el del listado de cuentas financieras")
    void coincideConElSaldoDeLaCuenta() {
        LocalDate start = YearMonth.from(today).atDay(1);
        opening(box, "75000", start.minusMonths(2));
        pay(start.minusMonths(1), box, "12000", "8000");
        expense(start.minusDays(3), box, "B 0001-00001", "Gas", "9000");
        transfer(start.minusDays(2), bank, box, "Retiro", "6000");
        pay(today, box, "4500");
        income(today, box, "I-000001", "Alquiler", "30000");
        cancelPayment(pay(today, box, "99999"));

        String body = accountant.get(URL + "?financialAccountId=" + box + "&from=" + start + "&to=" + today).body();
        String list = accountant.get("/api/financial-accounts").body();

        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo(amount(list, "$[?(@.id == " + box
                + ")].balance")).isEqualByComparingTo("126500");
    }

    // ------------------------------------------------------------------
    //  Elegir cuenta y período
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Opciones de cuentas: el contador ve todas las cuentas financieras, y el resumen sale también para una inactiva")
    void opcionesDeCuentas() {
        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", wallet);
        pay(LocalDate.of(2026, 7, 4), wallet, "8500");

        HttpResponse<String> list = accountant.get("/api/financial-accounts");
        HttpResponse<String> statement = accountant.get(URL + july() + "&financialAccountId=" + wallet);

        assertThat(list.statusCode()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(list.body(), "$[*].id"))
                .contains((int) box, (int) bank, (int) wallet);
        assertThat(statement.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(statement.body(), "$.financialAccount.isActive")).isFalse();
        assertThat(keys(statement.body())).containsExactly("S-000001");
    }

    @Test
    @DisplayName("Elegir período: entran los movimientos de las dos fechas límite, y los saldos son los de ese rango")
    void elegirPeriodo() {
        pay(LocalDate.of(2026, 7, 9), box, "1000");
        pay(LocalDate.of(2026, 7, 10), box, "2000");
        expense(LocalDate.of(2026, 7, 20), box, "B 0001-00001", "Gasto del 20", "500");
        expense(LocalDate.of(2026, 7, 21), box, "B 0001-00002", "Gasto del 21", "300");

        String body = accountant.get(URL + "?financialAccountId=" + box + "&from=2026-07-10&to=2026-07-20").body();

        assertThat((String) JsonPath.read(body, "$.from")).isEqualTo("2026-07-10");
        assertThat((String) JsonPath.read(body, "$.to")).isEqualTo("2026-07-20");
        assertThat(keys(body)).containsExactly("S-000002", "B 0001-00001");
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo("1000");
        assertThat(amount(body, "$.totalIn")).isEqualByComparingTo("2000");
        assertThat(amount(body, "$.totalOut")).isEqualByComparingTo("500");
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo("2500");
    }

    // ------------------------------------------------------------------
    //  Páginas
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Páginas: sin page ni size viene la primera página de 25, en el orden del resumen, y el total de líneas")
    void paginas() {
        lines(30, LocalDate.of(2026, 7, 10), "1000");

        String body = july(box);

        assertThat((Integer) JsonPath.read(body, "$.page")).isZero();
        assertThat((Integer) JsonPath.read(body, "$.size")).isEqualTo(25);
        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(30);
        assertThat(keys(body)).containsExactlyElementsOf(allKeys().subList(0, 25));
    }

    @Test
    @DisplayName("Cambiar de página: la primera y la segunda juntas son todo el resumen, sin repetir ni saltear líneas")
    void cambiarDePagina() {
        // Todo en la misma fecha y mezclando tipos: es donde un orden sin desempate repite o pierde líneas.
        LocalDate day = LocalDate.of(2026, 7, 10);
        lines(12, day, "100");
        for (int i = 1; i <= 8; i++) {
            income(day, box, String.format("I-%06d", i), "Ingreso " + i, "100");
            expense(day, box, String.format("B 0001-%05d", i), "Gasto " + i, "50");
        }
        transfer(day, bank, box, "Retiro del 10", "100");
        transfer(day, box, bank, "Depósito del 10", "100");

        List<String> page0 = keys(accountant.get(URL + july() + "&financialAccountId=" + box + "&page=0").body());
        List<String> page1 = keys(accountant.get(URL + july() + "&financialAccountId=" + box + "&page=1").body());

        List<String> joined = new ArrayList<>(page0);
        joined.addAll(page1);
        assertThat(page0).hasSize(25);
        assertThat(page1).hasSize(5);
        assertThat(joined).doesNotHaveDuplicates().containsExactlyElementsOf(allKeys());
    }

    @Test
    @DisplayName("Tamaño de página: con 50 o 100 vienen hasta esa cantidad, desde la primera línea")
    void tamanioDePagina() {
        lines(60, LocalDate.of(2026, 7, 10), "1000");

        String fifty = accountant.get(URL + july() + "&financialAccountId=" + box + "&size=50").body();
        String hundred = accountant.get(URL + july() + "&financialAccountId=" + box + "&size=100").body();

        assertThat((Integer) JsonPath.read(fifty, "$.page")).isZero();
        assertThat(keys(fifty)).hasSize(50).containsExactlyElementsOf(keys(hundred).subList(0, 50));
        assertThat(keys(hundred)).hasSize(60);
    }

    @Test
    @DisplayName("Saldos en cualquier página: en la segunda página cada saldo es el mismo que con todo junto, y los totales no cambian")
    void saldosEnCualquierPagina() {
        opening(box, "40000", LocalDate.of(2026, 6, 1));
        for (int i = 1; i <= 20; i++) {
            LocalDate day = LocalDate.of(2026, 7, i);
            pay(day, box, String.valueOf(1000 + i));
            expense(day, box, String.format("B 0001-%05d", i), "Gasto " + i, String.valueOf(300 + i));
        }

        String all = accountant.get(URL + july() + "&financialAccountId=" + box + "&size=100").body();
        String first = accountant.get(URL + july() + "&financialAccountId=" + box + "&page=0").body();
        String second = accountant.get(URL + july() + "&financialAccountId=" + box + "&page=1").body();

        assertThat(keys(second)).containsExactlyElementsOf(keys(all).subList(25, 40));
        assertThat(balances(second)).usingElementComparator(BigDecimal::compareTo)
                .containsExactlyElementsOf(balances(all).subList(25, 40));
        for (String field : List.of("$.openingBalance", "$.totalIn", "$.totalOut", "$.closingBalance")) {
            assertThat(amount(second, field)).as(field).isEqualByComparingTo(amount(all, field));
            assertThat(amount(first, field)).as(field).isEqualByComparingTo(amount(all, field));
        }
        assertThat((Integer) JsonPath.read(second, "$.total")).isEqualTo(40);
        assertRunningBalances(all, new BigDecimal("40000"));
    }

    // ------------------------------------------------------------------
    //  Permisos, no escribe nada y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Contador, administrador y secretaría: los tres ven el resumen; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");
        String url = URL + july() + "&financialAccountId=" + box;

        assertThat(accountant.get(url).statusCode()).isEqualTo(200);
        assertThat(loggedIn("secretaria@gmail.com").get(url).statusCode()).isEqualTo(200);
        assertThat(loggedIn("admin@gmail.com").get(url).statusCode()).isEqualTo(200);
        Errors.verify(loggedIn("portero@gmail.com").get(url), 403, "FORBIDDEN");
        Errors.verify(loggedIn("cobrador@gmail.com").get(url), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("Consultar no modifica: después de consultar y recorrer páginas, movimientos y cuentas quedan iguales")
    void consultarNoModifica() {
        opening(box, "40000", LocalDate.of(2026, 6, 1));
        lines(30, LocalDate.of(2026, 7, 10), "1000");
        expense(LocalDate.of(2026, 7, 11), box, "B 0001-00001", "Gas", "5000");
        transfer(LocalDate.of(2026, 7, 12), box, bank, "Depósito", "10000");
        String snapshot = "SELECT 'c' || id AS k, status::text AS s, amount::text AS a FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text FROM payments "
                + "UNION ALL SELECT 't' || id, status::text, total_amount::text FROM cash_transactions "
                + "UNION ALL SELECT 'x' || id, status::text, amount::text FROM account_transfers "
                + "UNION ALL SELECT 'f' || id, is_active::text, opening_balance::text || opening_date::text "
                + "FROM financial_accounts ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        accountant.get(URL + "?financialAccountId=" + box);
        accountant.get(URL + july() + "&financialAccountId=" + box + "&page=1");
        accountant.get(URL + july() + "&financialAccountId=" + bank + "&size=50");

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
    }

    @Test
    @DisplayName("Rango invertido: desde posterior a hasta responde VALIDATION_ERROR")
    void rangoInvertido() {
        HttpResponse<String> response = accountant.get(URL + "?financialAccountId=" + box
                + "&from=2026-07-31&to=2026-07-01");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsAnyOf("from", "to");
    }

    @Test
    @DisplayName("Tamaño de página inválido: un size distinto de 25, 50 o 100 responde VALIDATION_ERROR en size")
    void tamanioInvalido() {
        HttpResponse<String> response = accountant.get(URL + july() + "&financialAccountId=" + box + "&size=30");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("size");
    }

    @Test
    @DisplayName("Cuenta inexistente: responde 404 FINANCIAL_ACCOUNT_NOT_FOUND")
    void cuentaInexistente() {
        Errors.verify(accountant.get(URL + july() + "&financialAccountId=999999"), 404, "FINANCIAL_ACCOUNT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL + july() + "&financialAccountId=" + box), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String july() {
        return "?from=2026-07-01&to=2026-07-31";
    }

    /** La primera página del resumen de julio de 2026 de esa cuenta, con el tamaño por defecto. */
    private String july(long financialAccountId) {
        HttpResponse<String> response = accountant.get(URL + july() + "&financialAccountId=" + financialAccountId);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    /** Cómo se sigue cada línea: su comprobante, que en estos datos es único, o su detalle si no tiene. */
    private static List<String> keys(String body) {
        List<Map<String, Object>> items = JsonPath.read(body, "$.items");
        return items.stream().map(item -> (String) (item.get("reference") != null ? item.get("reference")
                : item.get("detail"))).toList();
    }

    /** Todas las líneas de julio de la caja en una sola página de 100, que alcanza para los datos de estos tests. */
    private List<String> allKeys() {
        return keys(accountant.get(URL + july() + "&financialAccountId=" + box + "&size=100").body());
    }

    private static List<BigDecimal> balances(String body) {
        List<Object> values = JsonPath.read(body, "$.items[*].balance");
        return values.stream().map(value -> new BigDecimal(value.toString()).stripTrailingZeros())
                .map(value -> value.scale() < 0 ? value.setScale(0) : value).toList();
    }

    /** Cada saldo = el anterior (o el inicial) + entrada − salida; el último es el saldo final. */
    private static void assertRunningBalances(String body, BigDecimal expectedOpening) {
        assertThat(amount(body, "$.openingBalance")).isEqualByComparingTo(expectedOpening);
        List<Map<String, Object>> items = JsonPath.read(body, "$.items");
        BigDecimal running = amount(body, "$.openingBalance");
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> item = items.get(i);
            Object in = item.get("amountIn");
            Object out = item.get("amountOut");
            assertThat(in == null ^ out == null).as("línea %d: entrada o salida, nunca las dos", i).isTrue();
            running = in != null ? running.add(new BigDecimal(in.toString()))
                    : running.subtract(new BigDecimal(out.toString()));
            assertThat(new BigDecimal(item.get("balance").toString())).as("saldo de la línea %d", i)
                    .isEqualByComparingTo(running);
        }
        assertThat(amount(body, "$.closingBalance")).isEqualByComparingTo(running);
    }

    private static BigDecimal amount(String body, String path) {
        Object value = JsonPath.read(body, path);
        if (value instanceof List<?> list) {
            assertThat(list).as(path).hasSize(1);
            value = list.get(0);
        }
        return new BigDecimal(value.toString());
    }

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                + "VALUES (?, ?, ?::financial_account_type, ?) RETURNING id", Long.class, code, name, type, accountId);
    }

    private void opening(long financialAccountId, String amount, LocalDate date) {
        jdbc.update("UPDATE financial_accounts SET opening_balance = ?, opening_date = ? WHERE id = ?",
                new BigDecimal(amount), Date.valueOf(date), financialAccountId);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /**
     * Un pago vigente en efectivo en esa cuenta financiera, con un cargo pagado por cada importe.
     * Recibos S-000001, S-000002… en el orden en que se cargan.
     */
    private long pay(LocalDate paidOn, long financialAccountId, String... amounts) {
        BigDecimal total = BigDecimal.ZERO;
        for (String amount : amounts) {
            total = total.add(new BigDecimal(amount));
        }
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount) VALUES (?, ?, ?, ?, ?, ?) RETURNING id", Long.class,
                "S-" + String.format("%06d", nextNumber++), person, cash, financialAccountId, Date.valueOf(paidOn), total);
        int line = 1;
        for (String amount : amounts) {
            jdbc.update("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, concept_id, "
                    + "description, amount, income_account_id, status, payment_id) "
                    + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PAID', ?)", period(YearMonth.from(paidOn)), member, person,
                    concept, "Cargo " + payment + "-" + line++, new BigDecimal(amount), fees, payment);
        }
        return payment;
    }

    /** Anula un cobro como lo deja la anulación: el pago anulado y sus cargos otra vez pendientes. */
    private void cancelPayment(long payment) {
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE payment_id = ?", payment);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = paid_on, cancelled_reason = 'Error' "
                + "WHERE id = ?", payment);
    }

    private void cancel(String table, long id) {
        String date = table.equals("account_transfers") ? "transfer_date" : "transaction_date";
        jdbc.update("UPDATE " + table + " SET status = 'CANCELLED', cancelled_on = " + date
                + ", cancelled_reason = 'Error' WHERE id = ?", id);
    }

    /** Muchos cobros de un cargo cada uno, todos en la misma fecha y en la caja. */
    private void lines(int count, LocalDate paidOn, String amount) {
        for (int i = 0; i < count; i++) {
            pay(paidOn, box, amount);
        }
    }

    private long income(LocalDate date, long financialAccountId, String receipt, String description, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, receipt_number) "
                + "VALUES ('INCOME', ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, rentals, financialAccountId, cash,
                Date.valueOf(date), description, new BigDecimal(amount), receipt);
    }

    private long expense(LocalDate date, long financialAccountId, String document, String description, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, document_number) "
                + "VALUES ('EXPENSE', ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, services, financialAccountId, cash,
                Date.valueOf(date), description, new BigDecimal(amount), document);
    }

    private long transfer(LocalDate date, long from, long to, String description, String amount) {
        return jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                + "transfer_date, amount, description) VALUES (?, ?, ?, ?, ?) RETURNING id", Long.class, from, to,
                Date.valueOf(date), new BigDecimal(amount), description);
    }
}
