package ar.org.centroblancoynegro.gestion.evaluacion.us110;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-110 · Exportar los reportes contables a PDF y Excel.
 *
 * Son de caja negra: preparan los movimientos con SQL directo, bajan los
 * archivos por HTTP como lo haría el navegador y los abren con POI (Excel) y
 * PDFBox (PDF). Casi todos usan julio de 2026 con el mismo juego de datos
 * ({@link #julyData()}). Para comparar con lo que muestra cada reporte, piden
 * también el JSON de la US-107, la US-108 y la US-109.
 *
 * Excel, según las notas de la historia y el contrato: la fila 1 es la de
 * encabezados y los textos de las filas especiales van en la segunda columna.
 *   Ingresos y egresos:  Cuenta | Descripción | Importe
 *   Ingresos detallados: Fecha | Concepto | Cuenta | Nombre de la cuenta | Cuenta financiera | Recibo | Importe
 *   Resumen de cuentas:  Fecha | Detalle | Otra cuenta | Comprobante | Entrada | Salida | Saldo
 *
 * El botón deshabilitado, el estado de «generando», el aviso de error y que
 * venga elegida la cuenta que se está viendo son de la pantalla y van en la
 * lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-110 · Exportar los reportes contables a PDF y Excel")
class US110ExportarReportesContablesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final String INCOME_EXPENSE = "/api/reports/income-expense";

    private static final String INCOME_DETAIL = "/api/reports/income-detail";

    private static final String STATEMENT = "/api/reports/financial-account-statement";

    private static final String JULY = "from=2026-07-01&to=2026-07-31";

    private static final List<String> INCOME_EXPENSE_HEADER = List.of("Cuenta", "Descripción", "Importe");

    private static final List<String> DETAIL_HEADER = List.of("Fecha", "Concepto", "Cuenta", "Nombre de la cuenta",
            "Cuenta financiera", "Recibo", "Importe");

    private static final List<String> STATEMENT_HEADER = List.of("Fecha", "Detalle", "Otra cuenta", "Comprobante",
            "Entrada", "Salida", "Saldo");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada, para los JSON y los errores. */
    Client accountant;

    /** El mismo contador, para bajar los archivos como bytes. */
    Downloader files;

    LocalDate today;

    long fees;

    long swimming;

    long rentals;

    long gas;

    long salaries;

    long box;

    long bank;

    long wallet;

    long cash;

    long concept;

    long member;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, pagos, movimientos, transferencias).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        jdbc.update("UPDATE people SET first_name = 'Lucas', last_name = 'Bianco' "
                + "WHERE id = (SELECT person_id FROM users WHERE email = 'contador@gmail.com')");
        accountant = loggedIn("contador@gmail.com");
        files = new Downloader("contador@gmail.com");

        long incomeRoot = account(null, "4.1", "Recursos del club", "INCOME", false);
        long sports = account(incomeRoot, "4.1.2", "Recursos deportivos", "INCOME", false);
        fees = account(incomeRoot, "4.1.1.01.001", "Cuotas sociales", "INCOME", true);
        swimming = account(sports, "4.1.2.06.001", "Natación pileta cubierta escuela", "INCOME", true);
        rentals = account(incomeRoot, "4.1.3.01.001", "Alquiler de salón", "INCOME", true);
        long expenseRoot = account(null, "4.2", "Gastos operativos", "EXPENSE", false);
        gas = account(expenseRoot, "4.2.7.01.003", "Gas pileta cubierta", "EXPENSE", true);
        salaries = account(expenseRoot, "4.3.1.01.001", "Sueldos intendencia", "EXPENSE", true);

        box = financialAccount("CAJA", "Caja sede", "CASH");
        bank = financialAccount("BCO", "Banco Provincia", "BANK");
        wallet = financialAccount("MP", "Mercado Pago", "BANK");
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);

        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, fees);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", Long.class, fees);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Juana', 'Peralta') "
                + "RETURNING id", Long.class);
        member = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1100, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                category);
    }

    /**
     * Julio de 2026. Recursos $276.000 (cuotas $17.000, natación $9.000, alquiler $250.000), gastos $204.000
     * (gas $89.000, sueldos $115.000), resultado $72.000.
     * Caja sede: entra $217.500 y sale $189.000. Banco Provincia: entra $158.500 y sale $115.000.
     */
    private void julyData() {
        pay("004522", LocalDate.of(2026, 7, 3), box, charge(fees, "Cuota social - Julio 2026", "8500"),
                charge(swimming, "Natación escuela - Julio 2026", "9000"));
        pay("004530", LocalDate.of(2026, 7, 5), bank, charge(fees, "Cuota social - Junio 2026", "8500"));
        income(LocalDate.of(2026, 7, 8), rentals, bank, "I-000001", "Alquiler salón - Evento", "50000");
        income(LocalDate.of(2026, 7, 9), rentals, box, null, "Subsidio Potenciar Deporte", "200000");
        expense(LocalDate.of(2026, 7, 10), gas, box, "B 0003-00189", "Factura gas - Camuzzi", "89000");
        expense(LocalDate.of(2026, 7, 12), salaries, bank, null, "Sueldos intendencia julio", "115000");
        transfer(LocalDate.of(2026, 7, 15), box, bank, "Depósito de caja", "100000");
    }

    // ------------------------------------------------------------------
    //  Desde cada reporte
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acción disponible: los tres reportes se exportan a PDF y a Excel")
    void accionDisponible() throws IOException {
        julyData();

        for (String url : List.of(INCOME_EXPENSE + "/export?" + JULY, INCOME_DETAIL + "/export?" + JULY,
                STATEMENT + "/export?" + JULY + "&financialAccountIds=" + box)) {
            HttpResponse<byte[]> pdf = files.get(url + "&format=pdf");
            HttpResponse<byte[]> xlsx = files.get(url + "&format=xlsx");

            assertThat(pdf.statusCode()).as(url).isEqualTo(200);
            assertThat(pdf.headers().firstValue("Content-Type")).as(url)
                    .hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
            try (PDDocument document = Loader.loadPDF(pdf.body())) {
                assertThat(document.getNumberOfPages()).as(url).isPositive();
            }
            assertThat(xlsx.statusCode()).as(url).isEqualTo(200);
            assertThat(xlsx.headers().firstValue("Content-Type")).as(url)
                    .hasValueSatisfying(v -> assertThat(v).startsWith(XLSX));
            try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx.body()))) {
                assertThat(workbook.getNumberOfSheets()).as(url).isPositive();
            }
        }
    }

    @Test
    @DisplayName("Respeta lo elegido: con período y filtros, cada Excel trae lo mismo que su reporte, en el mismo orden y con los mismos totales")
    void respetaLoElegido() throws IOException {
        julyData();
        pay("004600", LocalDate.of(2026, 8, 2), bank, charge(fees, "Cuota social - Agosto 2026", "8500"));

        // Ingresos y egresos con dos cuentas elegidas, una de cada bloque.
        String filter = JULY + "&accountIds=" + fees + "," + gas;
        String json = accountant.get(INCOME_EXPENSE + "?" + filter).body();
        try (Workbook workbook = excel(INCOME_EXPENSE + "/export?format=xlsx&" + filter)) {
            List<List<Object>> rows = rows(workbook.getSheetAt(0));
            assertThat(codesBetween(rows, "Recursos", "Total recursos"))
                    .containsExactlyElementsOf(JsonPath.<List<String>>read(json, "$.income[*].account.numberCode"));
            assertThat(codesBetween(rows, "Gastos", "Total gastos"))
                    .containsExactlyElementsOf(JsonPath.<List<String>>read(json, "$.expenses[*].account.numberCode"));
            assertThat(amountIn(rows, "Total recursos", 2)).isEqualByComparingTo(amount(json, "$.totalIncome"));
            assertThat(amountIn(rows, "Total gastos", 2)).isEqualByComparingTo(amount(json, "$.totalExpenses"));
            assertThat(amountIn(rows, "Resultado", 2)).isEqualByComparingTo(amount(json, "$.result"))
                    .isEqualByComparingTo("-72000");
        }

        // Ingresos detallados con cuentas del plan y cuenta financiera elegidas.
        filter = JULY + "&accountIds=" + fees + "," + rentals + "&financialAccountIds=" + bank;
        json = accountant.get(INCOME_DETAIL + "?" + filter + "&size=100").body();
        try (Workbook workbook = excel(INCOME_DETAIL + "/export?format=xlsx&" + filter)) {
            List<List<Object>> rows = rows(workbook.getSheetAt(0));
            List<List<Object>> lines = rows.subList(0, rows.size() - 1);
            assertThat(column(lines, 1)).containsExactlyElementsOf(JsonPath.<List<String>>read(json, "$.items[*].concept"));
            assertThat(amountIn(rows, "Total", 6)).isEqualByComparingTo(amount(json, "$.totalAmount"))
                    .isEqualByComparingTo("58500");
        }

        // Resumen de la caja en un período que no es el mes.
        filter = "from=2026-07-05&to=2026-07-31&financialAccountIds=" + box;
        json = accountant.get(STATEMENT + "?from=2026-07-05&to=2026-07-31&size=100&financialAccountId=" + box).body();
        try (Workbook workbook = excel(STATEMENT + "/export?format=xlsx&" + filter)) {
            List<List<Object>> rows = rows(workbook.getSheetAt(0));
            List<List<Object>> lines = statementLines(rows);
            assertThat(column(lines, 1)).containsExactlyElementsOf(JsonPath.<List<String>>read(json, "$.items[*].detail"));
            assertThat(amounts(column(lines, 6)))
                    .containsExactlyElementsOf(amounts(JsonPath.<List<Object>>read(json, "$.items[*].balance")));
            assertThat(amountIn(rows, "Saldo al 04/07/2026", 6)).isEqualByComparingTo(amount(json, "$.openingBalance"));
            assertThat(amountIn(rows, "Saldo al 31/07/2026", 6)).isEqualByComparingTo(amount(json, "$.closingBalance"));
        }
    }

    @Test
    @DisplayName("Todas las páginas: con 30 líneas (más que una página de 25) los archivos traen las 30")
    void todasLasPaginas() throws IOException {
        for (int i = 1; i <= 30; i++) {
            pay(String.format("007%03d", i), LocalDate.of(2026, 7, 10), box,
                    charge(fees, String.format("Cuota L-%02d - Julio 2026", i), "1000"));
        }

        try (Workbook detail = excel(INCOME_DETAIL + "/export?format=xlsx&" + JULY);
             Workbook statement = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            assertThat(rows(detail.getSheetAt(0))).hasSize(31);
            assertThat(amountIn(rows(detail.getSheetAt(0)), "Total", 6)).isEqualByComparingTo("30000");
            assertThat(statementLines(rows(statement.getSheetAt(0)))).hasSize(30);
        }
        String detailPdf = pdfText(INCOME_DETAIL + "/export?format=pdf&" + JULY);
        String statementPdf = pdfText(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + box);
        for (int i = 1; i <= 30; i++) {
            assertThat(detailPdf).as("línea %d en el PDF detallado", i).contains(String.format("Cuota L-%02d", i));
            assertThat(statementPdf).as("recibo %d en el PDF del resumen", i).contains(String.format("007%03d", i));
        }
    }

    // ------------------------------------------------------------------
    //  Ingresos y egresos por cuenta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Recursos y gastos: el bloque de recursos y el de gastos con sus cuentas y total, y al final el resultado, sin rubros")
    void recursosYGastos() throws IOException {
        julyData();

        try (Workbook workbook = excel(INCOME_EXPENSE + "/export?format=xlsx&" + JULY)) {
            Sheet sheet = workbook.getSheetAt(0);
            assertThat(header(sheet)).containsExactlyElementsOf(INCOME_EXPENSE_HEADER);
            List<List<Object>> rows = rows(sheet);
            assertThat(column(rows, 1)).containsExactly("Recursos", "Cuotas sociales", "Natación pileta cubierta escuela",
                    "Alquiler de salón", "Total recursos", "Gastos", "Gas pileta cubierta", "Sueldos intendencia",
                    "Total gastos", "Resultado");
            assertThat(column(rows, 0)).containsExactly(null, "4.1.1.01.001", "4.1.2.06.001", "4.1.3.01.001", null, null,
                    "4.2.7.01.003", "4.3.1.01.001", null, null);
            assertThat(amounts(column(rows, 2))).containsExactly(null, new BigDecimal("17000"), new BigDecimal("9000"),
                    new BigDecimal("250000"), new BigDecimal("276000"), null, new BigDecimal("89000"),
                    new BigDecimal("115000"), new BigDecimal("204000"), new BigDecimal("72000"));
        }

        String pdf = pdfText(INCOME_EXPENSE + "/export?format=pdf&" + JULY);
        assertThat(pdf).contains("Cuotas sociales", "Natación pileta cubierta escuela", "Alquiler de salón",
                "Gas pileta cubierta", "Sueldos intendencia", "276.000", "204.000", "72.000");
        assertThat(pdf).doesNotContain("Recursos deportivos", "Gastos operativos", "Recursos del club");
        assertThat(pdf.indexOf("Cuotas sociales")).as("recursos antes que gastos").isLessThan(pdf.indexOf("Gas pileta"));
    }

    // ------------------------------------------------------------------
    //  Ingresos detallados
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Línea por línea: una fila por línea con las columnas de la pantalla, sin el socio, y al final el total")
    void lineaPorLinea() throws IOException {
        julyData();

        try (Workbook workbook = excel(INCOME_DETAIL + "/export?format=xlsx&" + JULY)) {
            Sheet sheet = workbook.getSheetAt(0);
            assertThat(header(sheet)).containsExactlyElementsOf(DETAIL_HEADER);
            List<List<Object>> rows = rows(sheet);
            assertThat(rows).hasSize(6);
            List<Object> fee = rows.stream().filter(row -> "Cuota social - Julio 2026".equals(row.get(1))).findFirst()
                    .orElseThrow();
            assertThat(fee).containsExactly(LocalDate.of(2026, 7, 3), "Cuota social - Julio 2026", "4.1.1.01.001",
                    "Cuotas sociales", "Caja sede", "004522", new BigDecimal("8500"));
            assertThat(column(rows, 1)).containsExactlyInAnyOrder("Cuota social - Julio 2026",
                    "Natación escuela - Julio 2026", "Cuota social - Junio 2026", "Alquiler salón - Evento",
                    "Subsidio Potenciar Deporte", "Total");
            assertThat(rows.get(5).get(1)).isEqualTo("Total");
            assertThat(amountIn(rows, "Total", 6)).isEqualByComparingTo("276000");
            assertThat(allTexts(workbook)).doesNotContain("Peralta").doesNotContain("Juana");
        }

        String pdf = pdfText(INCOME_DETAIL + "/export?format=pdf&" + JULY);
        assertThat(pdf).contains("Cuota social - Julio 2026", "Subsidio Potenciar Deporte", "004522", "276.000");
        assertThat(pdf).doesNotContain("Peralta").doesNotContain("Juana");
    }

    // ------------------------------------------------------------------
    //  Resumen de cuentas financieras
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Elegir cuentas: se exportan una o varias cuentas, también una inactiva")
    void elegirCuentas() throws IOException {
        julyData();
        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", wallet);
        income(LocalDate.of(2026, 7, 20), rentals, wallet, "I-000002", "Cobro por billetera", "3000");

        try (Workbook one = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + wallet);
             Workbook three = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + wallet + ","
                     + box + "," + bank)) {
            assertThat(one.getNumberOfSheets()).isEqualTo(1);
            assertThat(column(statementLines(rows(one.getSheetAt(0))), 1)).containsExactly("Cobro por billetera");
            assertThat(three.getNumberOfSheets()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("Un resumen por cuenta: cada una con saldo inicial, líneas con su saldo, totales y saldo final, en el orden pedido")
    void unResumenPorCuenta() throws IOException {
        julyData();
        opening(box, "40000", LocalDate.of(2026, 6, 1));

        try (Workbook workbook = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + bank + ","
                + box)) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
            assertThat(workbook.getSheetName(0)).isEqualTo("Banco Provincia");
            assertThat(workbook.getSheetName(1)).isEqualTo("Caja sede");

            Sheet boxSheet = workbook.getSheetAt(1);
            assertThat(header(boxSheet)).containsExactlyElementsOf(STATEMENT_HEADER);
            List<List<Object>> rows = rows(boxSheet);
            assertThat(rows.get(0).get(1)).as("fila 2").isEqualTo("Saldo al 30/06/2026");
            assertThat(amount(rows.get(0).get(6))).isEqualByComparingTo("40000");
            List<List<Object>> lines = statementLines(rows);
            assertThat(column(lines, 1)).containsExactly("Cobro a socios", "Subsidio Potenciar Deporte",
                    "Factura gas - Camuzzi", "Depósito de caja");
            assertThat(amounts(column(lines, 6))).containsExactly(new BigDecimal("57500"), new BigDecimal("257500"),
                    new BigDecimal("168500"), new BigDecimal("68500"));
            assertThat(amountIn(rows, "Totales", 4)).isEqualByComparingTo("217500");
            assertThat(amountIn(rows, "Totales", 5)).isEqualByComparingTo("189000");
            assertThat(rows.get(rows.size() - 1).get(1)).isEqualTo("Saldo al 31/07/2026");
            assertThat(amount(rows.get(rows.size() - 1).get(6))).isEqualByComparingTo("68500");

            List<List<Object>> bankRows = rows(workbook.getSheetAt(0));
            assertThat(amountIn(bankRows, "Saldo al 30/06/2026", 6)).isEqualByComparingTo("0");
            assertThat(amountIn(bankRows, "Totales", 4)).isEqualByComparingTo("158500");
            assertThat(amountIn(bankRows, "Totales", 5)).isEqualByComparingTo("115000");
            assertThat(amountIn(bankRows, "Saldo al 31/07/2026", 6)).isEqualByComparingTo("43500");
        }

        String pdf = pdfText(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + bank + "," + box);
        assertThat(pdf.indexOf("Sueldos intendencia julio")).as("banco antes que caja")
                .isLessThan(pdf.indexOf("Factura gas - Camuzzi"));
        assertThat(pdf).contains("68.500", "43.500", "217.500", "189.000");
    }

    @Test
    @DisplayName("Separación entre cuentas: en el PDF cada cuenta en páginas propias, en el Excel una hoja con el nombre de la cuenta")
    void separacionEntreCuentas() throws IOException {
        long first = financialAccount("COB1", "Cobranza a rendir - Sosa, Ramón: zona norte", "CASH");
        long second = financialAccount("COB2", "Cobranza a rendir - Sosa, Ramón: zona sur", "CASH");
        expense(LocalDate.of(2026, 7, 4), gas, box, null, "Gasto solo de la caja", "1000");
        expense(LocalDate.of(2026, 7, 5), gas, bank, null, "Gasto solo del banco", "2000");
        income(LocalDate.of(2026, 7, 6), rentals, first, null, "Ingreso zona norte", "3000");
        income(LocalDate.of(2026, 7, 7), rentals, second, null, "Ingreso zona sur", "4000");
        String ids = box + "," + bank + "," + first + "," + second;

        try (Workbook workbook = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + ids)) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(4);
            assertThat(workbook.getSheetName(0)).isEqualTo("Caja sede");
            assertThat(workbook.getSheetName(1)).isEqualTo("Banco Provincia");
            Set<String> names = new HashSet<>();
            for (int i = 2; i < 4; i++) {
                String name = workbook.getSheetName(i);
                assertThat(name).hasSizeLessThanOrEqualTo(31).doesNotContain("/", "\\", "?", "*", ":", "[", "]")
                        .startsWith("Cobranza a rendir");
                names.add(name);
            }
            assertThat(names).as("las dos cobranzas con nombres distintos").hasSize(2);
            assertThat(column(statementLines(rows(workbook.getSheetAt(2))), 1)).containsExactly("Ingreso zona norte");
            assertThat(column(statementLines(rows(workbook.getSheetAt(3))), 1)).containsExactly("Ingreso zona sur");
        }

        byte[] bytes = files.get(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + ids).body();
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            List<String> marks = List.of("Gasto solo de la caja", "Gasto solo del banco", "Ingreso zona norte",
                    "Ingreso zona sur");
            assertThat(new PDFTextStripper().getText(pdf)).contains(marks);
            assertThat(pdf.getNumberOfPages()).isGreaterThanOrEqualTo(4);
            for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                String text = pageText(pdf, page);
                long accounts = marks.stream().filter(text::contains).count();
                assertThat(accounts).as("cuentas en la página %d", page).isLessThanOrEqualTo(1);
            }
        }
    }

    @Test
    @DisplayName("Cuenta sin movimientos: su resumen aparece igual, con saldo inicial igual al final y el aviso de que no hubo movimientos")
    void cuentaSinMovimientos() throws IOException {
        julyData();
        opening(wallet, "5000", LocalDate.of(2026, 6, 1));

        try (Workbook workbook = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box + ","
                + wallet)) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
            List<List<Object>> rows = rows(workbook.getSheetAt(1));
            assertThat(workbook.getSheetName(1)).isEqualTo("Mercado Pago");
            assertThat(amountIn(rows, "Saldo al 30/06/2026", 6)).isEqualByComparingTo("5000");
            assertThat(column(rows, 1)).contains("No hubo movimientos en este período");
            assertThat(statementLines(rows)).isEmpty();
            assertThat(amountIn(rows, "Saldo al 31/07/2026", 6)).isEqualByComparingTo("5000");
        }

        String pdf = pdfText(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + wallet);
        assertThat(pdf).contains("Mercado Pago", "No hubo movimientos en este período", "5.000");
    }

    @Test
    @DisplayName("Sin cuentas elegidas: exportar el resumen sin cuentas responde VALIDATION_ERROR en financialAccountIds")
    void sinCuentasElegidas() {
        julyData();

        for (String format : List.of("pdf", "xlsx")) {
            HttpResponse<String> response = accountant.get(STATEMENT + "/export?format=" + format + "&" + JULY);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("financialAccountIds");
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    //  Formatos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Excel con datos: importes y saldos como número, fechas como fecha, cuentas y recibos como texto")
    void excelConDatos() throws IOException {
        julyData();

        try (Workbook expense = excel(INCOME_EXPENSE + "/export?format=xlsx&" + JULY);
             Workbook detail = excel(INCOME_DETAIL + "/export?format=xlsx&" + JULY);
             Workbook statement = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            Row account = rowWith(expense.getSheetAt(0), "Cuotas sociales");
            assertThat(account.getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(account.getCell(2).getCellType()).isEqualTo(CellType.NUMERIC);

            Row line = rowWith(detail.getSheetAt(0), "Cuota social - Julio 2026");
            assertThat(isDate(line.getCell(0))).as("fecha").isTrue();
            assertThat(line.getCell(2).getCellType()).as("número de cuenta").isEqualTo(CellType.STRING);
            assertThat(line.getCell(5).getCellType()).as("recibo").isEqualTo(CellType.STRING);
            assertThat(line.getCell(5).getStringCellValue()).isEqualTo("004522");
            assertThat(line.getCell(6).getCellType()).as("importe").isEqualTo(CellType.NUMERIC);
            assertThat(line.getCell(6).getNumericCellValue()).isEqualTo(8500d);
            assertThat(rowWith(detail.getSheetAt(0), "Total").getCell(6).getCellType()).isEqualTo(CellType.NUMERIC);

            Row movement = rowWith(statement.getSheetAt(0), "Factura gas - Camuzzi");
            assertThat(isDate(movement.getCell(0))).as("fecha").isTrue();
            assertThat(movement.getCell(3).getStringCellValue()).isEqualTo("B 0003-00189");
            assertThat(movement.getCell(5).getCellType()).as("salida").isEqualTo(CellType.NUMERIC);
            assertThat(movement.getCell(6).getCellType()).as("saldo").isEqualTo(CellType.NUMERIC);
            assertThat(rowWith(statement.getSheetAt(0), "Cobro a socios").getCell(3).getStringCellValue())
                    .isEqualTo("004522");
        }
    }

    @Test
    @DisplayName("Datos vacíos: sin recibo o sin entrada o salida, la celda del Excel queda vacía, sin guiones ni «null»")
    void datosVacios() throws IOException {
        julyData();

        try (Workbook detail = excel(INCOME_DETAIL + "/export?format=xlsx&" + JULY);
             Workbook statement = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            assertThat(isEmpty(rowWith(detail.getSheetAt(0), "Subsidio Potenciar Deporte").getCell(5))).as("recibo").isTrue();

            Sheet sheet = statement.getSheetAt(0);
            Row subsidy = rowWith(sheet, "Subsidio Potenciar Deporte");
            assertThat(isEmpty(subsidy.getCell(3))).as("comprobante").isTrue();
            assertThat(isEmpty(subsidy.getCell(5))).as("salida de una entrada").isTrue();
            Row transfer = rowWith(sheet, "Depósito de caja");
            assertThat(isEmpty(transfer.getCell(4))).as("entrada de una salida").isTrue();
            assertThat(isEmpty(transfer.getCell(3))).as("comprobante de una transferencia").isTrue();
            assertThat(isEmpty(rowWith(sheet, "Cobro a socios").getCell(2))).as("otra cuenta de un cobro").isTrue();
            assertThat(text(transfer.getCell(2))).isEqualTo("Banco Provincia");

            for (Workbook workbook : List.of(detail, statement)) {
                for (String value : allTexts(workbook)) {
                    assertThat(value.trim()).isNotIn("-", "—", "–").isNotEqualToIgnoringCase("null");
                }
            }
        }
    }

    @Test
    @DisplayName("Negativos: un resultado o un saldo negativo es número negativo en el Excel y lleva el signo menos en el PDF")
    void negativos() throws IOException {
        pay("004522", LocalDate.of(2026, 7, 3), box, charge(fees, "Cuota social - Julio 2026", "8500"));
        expense(LocalDate.of(2026, 7, 10), gas, box, null, "Factura gas - Camuzzi", "300000");

        try (Workbook expense = excel(INCOME_EXPENSE + "/export?format=xlsx&" + JULY);
             Workbook statement = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            assertThat(rowWith(expense.getSheetAt(0), "Resultado").getCell(2).getNumericCellValue()).isEqualTo(-291500d);
            assertThat(rowWith(statement.getSheetAt(0), "Saldo al 31/07/2026").getCell(6).getNumericCellValue())
                    .isEqualTo(-291500d);
        }
        String minus = "[-−]\\s*\\$?\\s*291\\.500";
        assertThat(pdfText(INCOME_EXPENSE + "/export?format=pdf&" + JULY)).containsPattern(minus);
        assertThat(pdfText(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + box))
                .containsPattern(minus);
    }

    @Test
    @DisplayName("PDF legible: club, logo, nombre del reporte, período, filtros, fecha de generación, quién lo generó y páginas numeradas")
    void pdfLegible() throws IOException {
        for (int i = 1; i <= 120; i++) {
            pay(String.format("008%03d", i), LocalDate.of(2026, 7, 10), bank,
                    charge(fees, String.format("Cuota P-%03d - Julio 2026", i), "1000"));
        }
        pay("009001", LocalDate.of(2026, 7, 11), box, charge(fees, "Cuota en caja - Julio 2026", "1000"));

        byte[] bytes = files.get(INCOME_DETAIL + "/export?format=pdf&" + JULY + "&financialAccountIds=" + bank).body();

        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(pdf);
            int firstRow = text.indexOf("Cuota P-001");
            assertThat(firstRow).as("la primera línea").isPositive();
            String header = text.substring(0, firstRow);
            assertThat(header.toLowerCase()).as("el nombre del club, con cualquier mayúscula")
            .contains("centro blanco y negro");
            assertThat(header).contains("Ingresos detallados", "01/07/2026", "31/07/2026");
            assertThat(header).as("el filtro de cuenta financiera").contains("Banco Provincia");
            assertThat(header).as("la fecha de generación").contains(today.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")));
            assertThat(header).as("quién lo generó").contains("Bianco").contains("Lucas");
            assertThat(text).doesNotContain("Cuota en caja");
            assertThat(hasImage(pdf.getPage(0))).as("el logo en la primera página").isTrue();

            int pages = pdf.getNumberOfPages();
            assertThat(pages).as("120 líneas no entran en una página").isGreaterThan(1);
            for (int page = 1; page <= pages; page++) {
                String pageText = pageText(pdf, page);
                assertThat(pageText).as("número de la página %d", page).containsPattern("\\b" + page + "\\b");
                assertThat(pageText).as("total de páginas en la página %d", page).containsPattern("\\b" + pages + "\\b");
            }
        }
    }

    @Test
    @DisplayName("Mismos datos en los dos: el PDF trae las mismas líneas, totales y saldos que el Excel")
    void mismosDatosEnLosDos() throws IOException {
        julyData();
        opening(box, "40000", LocalDate.of(2026, 6, 1));

        try (Workbook detail = excel(INCOME_DETAIL + "/export?format=xlsx&" + JULY)) {
            String pdf = pdfText(INCOME_DETAIL + "/export?format=pdf&" + JULY);
            for (List<Object> row : rows(detail.getSheetAt(0))) {
                assertThat(pdf).contains((String) row.get(1)).contains(ars(row.get(6)));
                if (row.get(5) != null) {
                    assertThat(pdf).contains((String) row.get(5));
                }
            }
        }
        try (Workbook statement = excel(STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            String pdf = pdfText(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + box);
            List<List<Object>> rows = rows(statement.getSheetAt(0));
            for (List<Object> line : statementLines(rows)) {
                assertThat(pdf).contains((String) line.get(1));
                if (line.get(3) != null) {
                    assertThat(pdf).contains((String) line.get(3));
                }
            }
            for (List<Object> row : rows) {
                for (int column = 4; column <= 6; column++) {
                    if (row.get(column) != null) {
                        assertThat(pdf).as("%s, columna %d", row.get(1), column).contains(ars(row.get(column)));
                    }
                }
            }
        }
        try (Workbook expense = excel(INCOME_EXPENSE + "/export?format=xlsx&" + JULY)) {
            String pdf = pdfText(INCOME_EXPENSE + "/export?format=pdf&" + JULY);
            for (List<Object> row : rows(expense.getSheetAt(0))) {
                if (row.get(2) != null) {
                    assertThat(pdf).as((String) row.get(1)).contains(ars(row.get(2)));
                }
                if (row.get(0) != null) {
                    assertThat(pdf).contains((String) row.get(0), (String) row.get(1));
                }
            }
        }
    }

    @Test
    @DisplayName("Acentos y caracteres: tildes y eñes se leen bien en el Excel y en el PDF de los tres reportes")
    void acentosYCaracteres() throws IOException {
        long party = account(null, "4.1.9.01.001", "Peña de año nuevo", "INCOME", true);
        long munozBox = financialAccount("MZ", "Caja Muñoz", "CASH");
        income(LocalDate.of(2026, 7, 8), party, munozBox, "I-000001", "Peña: entradas vendidas en la sesión", "5000");

        String statement = STATEMENT + "/export?format=%s&" + JULY + "&financialAccountIds=" + munozBox;
        for (String url : List.of(INCOME_EXPENSE + "/export?format=%s&" + JULY,
                INCOME_DETAIL + "/export?format=%s&" + JULY, statement)) {
            String pdf = pdfText(String.format(url, "pdf"));
            try (Workbook workbook = excel(String.format(url, "xlsx"))) {
                String excel = String.join("\n", allTexts(workbook)) + "\n" + workbook.getSheetName(0);
                for (String content : List.of(pdf, excel)) {
                    assertThat(content).as(url).containsAnyOf("Peña de año nuevo", "Peña: entradas vendidas en la sesión");
                }
            }
        }
        assertThat(pdfText(String.format(statement, "pdf"))).contains("Caja Muñoz", "Peña: entradas vendidas en la sesión");
        try (Workbook workbook = excel(String.format(statement, "xlsx"))) {
            assertThat(workbook.getSheetName(0)).isEqualTo("Caja Muñoz");
        }
    }

    @Test
    @DisplayName("Sin resultados: ingresos y egresos o ingresos detallados sin líneas responden NOTHING_TO_EXPORT, sin archivo")
    void sinResultados() {
        julyData();

        for (String url : List.of(INCOME_EXPENSE, INCOME_DETAIL)) {
            for (String format : List.of("pdf", "xlsx")) {
                HttpResponse<String> response = accountant.get(url + "/export?format=" + format
                        + "&from=2026-01-01&to=2026-01-31");
                Errors.verify(response, 409, "NOTHING_TO_EXPORT");
                assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("Nombre del archivo: reporte y período, ingresos-y-egresos_desde_hasta, ingresos-detallados_… y resumen-de-cuentas_…")
    void nombreDelArchivo() {
        julyData();

        Map<String, String> names = Map.of(
                INCOME_EXPENSE + "/export?" + JULY, "ingresos-y-egresos_2026-07-01_2026-07-31",
                INCOME_DETAIL + "/export?" + JULY, "ingresos-detallados_2026-07-01_2026-07-31",
                STATEMENT + "/export?" + JULY + "&financialAccountIds=" + box + "," + bank,
                "resumen-de-cuentas_2026-07-01_2026-07-31");
        for (Map.Entry<String, String> entry : names.entrySet()) {
            for (String format : List.of("pdf", "xlsx")) {
                HttpResponse<byte[]> response = files.get(entry.getKey() + "&format=" + format);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Disposition")).hasValueSatisfying(v ->
                        assertThat(v).contains("attachment").contains(entry.getValue() + "." + format));
            }
        }
    }

    // ------------------------------------------------------------------
    //  Permisos, no escribe nada y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Contador, administrador y secretaría: los tres exportan; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        julyData();
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");

        for (String url : List.of(INCOME_EXPENSE + "/export?format=xlsx&" + JULY,
                INCOME_DETAIL + "/export?format=pdf&" + JULY,
                STATEMENT + "/export?format=xlsx&" + JULY + "&financialAccountIds=" + box)) {
            assertThat(files.get(url).statusCode()).as(url).isEqualTo(200);
            assertThat(new Downloader("secretaria@gmail.com").get(url).statusCode()).as(url).isEqualTo(200);
            assertThat(new Downloader("admin@gmail.com").get(url).statusCode()).as(url).isEqualTo(200);
            Errors.verify(loggedIn("portero@gmail.com").get(url), 403, "FORBIDDEN");
            Errors.verify(loggedIn("cobrador@gmail.com").get(url), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Exportar no modifica: después de exportar los tres reportes, movimientos y cuentas quedan iguales")
    void exportarNoModifica() {
        julyData();
        opening(box, "40000", LocalDate.of(2026, 6, 1));
        String snapshot = "SELECT 'c' || id AS k, status::text AS s, amount::text AS a FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text FROM payments "
                + "UNION ALL SELECT 't' || id, status::text, total_amount::text FROM cash_transactions "
                + "UNION ALL SELECT 'x' || id, status::text, amount::text FROM account_transfers "
                + "UNION ALL SELECT 'f' || id, is_active::text, opening_balance::text || opening_date::text "
                + "FROM financial_accounts "
                + "UNION ALL SELECT 'a' || id, is_active::text, name FROM accounts ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        for (String format : List.of("pdf", "xlsx")) {
            files.get(INCOME_EXPENSE + "/export?format=" + format + "&" + JULY);
            files.get(INCOME_DETAIL + "/export?format=" + format + "&" + JULY);
            files.get(STATEMENT + "/export?format=" + format + "&" + JULY + "&financialAccountIds=" + box + "," + bank);
        }

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
    }

    @Test
    @DisplayName("Formato inválido: un format distinto de pdf o xlsx responde VALIDATION_ERROR en format")
    void formatoInvalido() {
        julyData();

        for (String url : List.of(INCOME_EXPENSE + "/export?" + JULY, INCOME_DETAIL + "/export?" + JULY,
                STATEMENT + "/export?" + JULY + "&financialAccountIds=" + box)) {
            HttpResponse<String> response = accountant.get(url + "&format=csv");
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).as(url).contains("format");
        }
    }

    @Test
    @DisplayName("Rango invertido: desde posterior a hasta responde VALIDATION_ERROR en los tres")
    void rangoInvertido() {
        julyData();
        String range = "from=2026-07-31&to=2026-07-01";

        for (String url : List.of(INCOME_EXPENSE + "/export?format=pdf&" + range,
                INCOME_DETAIL + "/export?format=xlsx&" + range,
                STATEMENT + "/export?format=pdf&" + range + "&financialAccountIds=" + box)) {
            HttpResponse<String> response = accountant.get(url);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).as(url).containsAnyOf("from", "to");
        }
    }

    @Test
    @DisplayName("Cuenta inexistente: una cuenta financiera que no existe en el resumen responde 404 FINANCIAL_ACCOUNT_NOT_FOUND")
    void cuentaInexistente() {
        julyData();

        Errors.verify(accountant.get(STATEMENT + "/export?format=pdf&" + JULY + "&financialAccountIds=" + box + ",999999"),
                404, "FINANCIAL_ACCOUNT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(INCOME_DETAIL + "/export?format=pdf&" + JULY), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas para leer los archivos
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private Workbook excel(String path) throws IOException {
        HttpResponse<byte[]> response = files.get(path);
        assertThat(response.statusCode()).as("%s → %s", path, new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo(200);
        return new XSSFWorkbook(new ByteArrayInputStream(response.body()));
    }

    private String pdfText(String path) throws IOException {
        HttpResponse<byte[]> response = files.get(path);
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(response.body())) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private static String pageText(PDDocument pdf, int page) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(page);
        stripper.setEndPage(page);
        return stripper.getText(pdf);
    }

    private static boolean hasImage(PDPage page) throws IOException {
        PDResources resources = page.getResources();
        if (resources == null) {
            return false;
        }
        for (COSName name : resources.getXObjectNames()) {
            if (resources.isImageXObject(name)) {
                return true;
            }
        }
        return false;
    }

    /** Los textos de la fila 1, la de encabezados. */
    private static List<String> header(Sheet sheet) {
        List<String> names = new ArrayList<>();
        Row row = sheet.getRow(0);
        assertThat(row).as("fila de encabezados").isNotNull();
        for (int i = 0; i < row.getLastCellNum(); i++) {
            String value = text(row.getCell(i));
            if (value != null) {
                names.add(value);
            }
        }
        return names;
    }

    /**
     * Las filas de la 2 en adelante, sin las vacías, con 7 columnas (3 en ingresos y egresos):
     * texto como String, fecha como LocalDate, número como BigDecimal y celda vacía como null.
     */
    private static List<List<Object>> rows(Sheet sheet) {
        int width = sheet.getRow(0).getLastCellNum() <= 3 ? 3 : 7;
        List<List<Object>> rows = new ArrayList<>();
        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            List<Object> values = new ArrayList<>();
            boolean any = false;
            for (int c = 0; c < width; c++) {
                Object value = value(row.getCell(c));
                any |= value != null;
                values.add(value);
            }
            if (any) {
                rows.add(values);
            }
        }
        return rows;
    }

    private static Object value(Cell cell) {
        if (isEmpty(cell)) {
            return null;
        }
        if (cell.getCellType() == CellType.NUMERIC || cell.getCellType() == CellType.FORMULA
                && cell.getCachedFormulaResultType() == CellType.NUMERIC) {
            if (DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            BigDecimal number = new BigDecimal(String.valueOf(cell.getNumericCellValue())).stripTrailingZeros();
            return number.scale() < 0 ? number.setScale(0) : number;
        }
        return text(cell);
    }

    private static boolean isEmpty(Cell cell) {
        return cell == null || cell.getCellType() == CellType.BLANK
                || cell.getCellType() == CellType.STRING && cell.getStringCellValue().isEmpty();
    }

    private static boolean isDate(Cell cell) {
        return cell != null && cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell);
    }

    private static String text(Cell cell) {
        if (cell == null || cell.getCellType() != CellType.STRING) {
            return null;
        }
        String value = cell.getStringCellValue().trim();
        return value.isEmpty() ? null : value;
    }

    /** Todos los textos de todas las hojas, encabezados incluidos. */
    private static List<String> allTexts(Workbook workbook) {
        List<String> texts = new ArrayList<>();
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (cell.getCellType() == CellType.STRING) {
                        texts.add(cell.getStringCellValue());
                    }
                }
            }
        }
        return texts;
    }

    /** La fila cuya segunda columna dice exactamente ese texto. */
    private static Row rowWith(Sheet sheet, String secondColumn) {
        for (Row row : sheet) {
            if (secondColumn.equals(text(row.getCell(1)))) {
                return row;
            }
        }
        throw new AssertionError("no hay una fila «" + secondColumn + "» en la hoja " + sheet.getSheetName());
    }

    private static List<Object> column(List<List<Object>> rows, int index) {
        List<Object> values = new ArrayList<>();
        for (List<Object> row : rows) {
            values.add(row.get(index));
        }
        return values;
    }

    /** Los números de cuenta entre una fila de título y la de su total. */
    private static List<Object> codesBetween(List<List<Object>> rows, String title, String total) {
        List<Object> labels = column(rows, 1);
        return column(rows.subList(labels.indexOf(title) + 1, labels.indexOf(total)), 0);
    }

    /** Las líneas del resumen: todo menos «Saldo al…», «Totales» y el aviso de sin movimientos. */
    private static List<List<Object>> statementLines(List<List<Object>> rows) {
        List<List<Object>> lines = new ArrayList<>();
        for (List<Object> row : rows) {
            Object label = row.get(1);
            boolean special = row.get(0) == null && label instanceof String text
                    && (text.startsWith("Saldo al ") || text.equals("Totales") || text.startsWith("No hubo movimientos"));
            if (!special) {
                lines.add(row);
            }
        }
        return lines;
    }

    private static BigDecimal amountIn(List<List<Object>> rows, String label, int column) {
        for (List<Object> row : rows) {
            if (label.equals(row.get(1))) {
                return amount(row.get(column));
            }
        }
        throw new AssertionError("no hay una fila «" + label + "»");
    }

    private static BigDecimal amount(Object value) {
        assertThat(value).as("importe").isInstanceOf(BigDecimal.class);
        return (BigDecimal) value;
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    /** Importes comparables: sin ceros de más, y null queda null. */
    private static List<BigDecimal> amounts(List<?> values) {
        List<BigDecimal> result = new ArrayList<>();
        for (Object value : values) {
            if (value == null) {
                result.add(null);
                continue;
            }
            BigDecimal number = new BigDecimal(value.toString()).stripTrailingZeros();
            result.add(number.scale() < 0 ? number.setScale(0) : number);
        }
        return result;
    }

    /** Un importe como en pantalla y en el PDF, con punto de miles y sin decimales: 217500 → «217.500». */
    private static String ars(Object value) {
        DecimalFormat format = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.forLanguageTag("es-AR")));
        return format.format(((BigDecimal) value).abs());
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private long account(Long parentId, String numberCode, String name, String type, boolean postable) {
        return jdbc.queryForObject("INSERT INTO accounts (parent_id, number_code, name, account_type, is_postable, "
                + "is_active) VALUES (?, ?, ?, ?::account_type, ?, true) RETURNING id", Long.class, parentId,
                numberCode, name, type, postable);
    }

    private long financialAccount(String code, String name, String type) {
        long accountId = account(null, "1.1." + code, "Activo " + code, "ASSET", true);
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

    /** Un cargo pendiente del socio en julio de 2026, con su descripción y su cuenta. */
    private long charge(long incomeAccountId, String description, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class,
                period(YearMonth.of(2026, 7)), member, person, concept, description, new BigDecimal(amount),
                incomeAccountId);
    }

    /** Un pago vigente en efectivo, a nombre del socio, que cubre esos cargos. */
    private long pay(String receipt, LocalDate paidOn, long financialAccountId, long... chargeIds) {
        String ids = java.util.Arrays.stream(chargeIds).mapToObj(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount) VALUES (?, ?, ?, ?, ?, (SELECT sum(amount) FROM charges "
                + "WHERE id IN (" + ids + "))) RETURNING id", Long.class, receipt, person, cash, financialAccountId,
                Date.valueOf(paidOn));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id IN (" + ids + ")", payment);
        return payment;
    }

    private long income(LocalDate date, long resultAccountId, long financialAccountId, String receipt,
                        String description, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, receipt_number) "
                + "VALUES ('INCOME', ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, resultAccountId,
                financialAccountId, cash, Date.valueOf(date), description, new BigDecimal(amount), receipt);
    }

    private long expense(LocalDate date, long resultAccountId, long financialAccountId, String document,
                         String description, String amount) {
        return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                + "payment_method_id, transaction_date, description, total_amount, document_number) "
                + "VALUES ('EXPENSE', ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, resultAccountId,
                financialAccountId, cash, Date.valueOf(date), description, new BigDecimal(amount), document);
    }

    private long transfer(LocalDate date, long from, long to, String description, String amount) {
        return jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                + "transfer_date, amount, description) VALUES (?, ?, ?, ?, ?) RETURNING id", Long.class, from, to,
                Date.valueOf(date), new BigDecimal(amount), description);
    }

    // ------------------------------------------------------------------
    //  Descargas: el Client de soporte lee texto; los archivos se bajan como bytes
    // ------------------------------------------------------------------

    /** Un navegador propio: pide la cookie XSRF, inicia sesión con el formulario y baja los archivos como bytes. */
    private final class Downloader {

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);

        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

        Downloader(String email) {
            send(HttpRequest.newBuilder(uri("/api/auth/me")).GET().build(), HttpResponse.BodyHandlers.discarding());
            String token = cookies.getCookieStore().getCookies().stream()
                    .filter(c -> c.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElse("");
            String form = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password="
                    + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            HttpResponse<Void> login = send(HttpRequest.newBuilder(uri("/api/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-XSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.discarding());
            assertThat(login.statusCode()).as("ingreso de %s", email).isEqualTo(204);
        }

        HttpResponse<byte[]> get(String path) {
            return send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        private URI uri(String path) {
            return URI.create("http://localhost:" + port + path);
        }

        private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            try {
                return http.send(request, handler);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
