package ar.org.centroblancoynegro.gestion.evaluacion.us54;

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
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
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
 * Tests ocultos de la US-54 · Ver y buscar cobros registrados.
 *
 * Son de caja negra: los cobros, sus cargos y sus anulaciones se cargan con
 * SQL directo, y el listado, el detalle y la exportación se piden por HTTP.
 *
 * Datos base: Caja (efectivo), Banco Nación (banco) y la cartera de cheques;
 * los medios Efectivo, Transferencia y Cheque. Socios Sosa Camila (DNI
 * 30111222), Sosa Laura (DNI 31222333) y Ferreyra Tomás; Almada Jorge
 * (DNI 20333444) paga sin ser socio. Casi todos los cobros son de septiembre
 * de 2026, salvo los que prueban el mes en curso.
 *
 * Que no se pueda exportar sin resultados, las acciones del listado y que el
 * contador no vea registrar ni anular son de la pantalla y van en la lista
 * de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-54 · Ver y buscar cobros registrados")
class US54VerYBuscarCobrosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/payments";

    private static final LocalDate SEP_1 = LocalDate.of(2026, 9, 1);

    private static final String SEPTEMBER = "from=2026-09-01&to=2026-09-30";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long cashBox;

    long bank;

    long checkWallet;

    long cash;

    long transfer;

    long check;

    long incomeAccount;

    long category;

    long concept;

    long period;

    long camila;

    long laura;

    long tomas;

    long almada;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cobros, cargos, cheques, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, "
                + "billable_concepts, payment_methods, financial_accounts, payments RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = account("4.1.1.01.001", "Cuotas sociales", "INCOME");
        cashBox = financialAccount("CAJA", "Caja", "CASH", account("1.1.1.01.001", "Caja", "ASSET"));
        bank = financialAccount("BNA", "Banco Nación", "BANK", account("1.1.1.02.001", "Banco Nación", "ASSET"));
        checkWallet = financialAccount("CARTERA", "Cheques en cartera", "CHECKS",
                account("1.1.1.03.001", "Valores a depositar", "ASSET"));
        cash = paymentMethod("CASH", "Efectivo", "CASH");
        transfer = paymentMethod("TRANSFER", "Transferencia", "BANK");
        check = paymentMethod("CHECK", "Cheque", "CHECKS");

        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, incomeAccount);
        period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) "
                + "VALUES (2026, 9, DATE '2026-09-10') RETURNING id", Long.class);

        camila = member("Camila", "Sosa", "30111222", 1001);
        laura = member("Laura", "Sosa", "31222333", 1002);
        tomas = member("Tomás", "Ferreyra", "32333444", 1003);
        almada = person("Jorge", "Almada", "20333444");
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: sin filtros muestra los cobros del mes en curso, del más reciente al más antiguo y por recibo mayor")
    void listado() {
        LocalDate monthStart = today.withDayOfMonth(1);
        long a = payment("S-000010", personOf(camila), cash, cashBox, today, "1000");
        long b = payment("S-000011", personOf(camila), cash, cashBox, today, "1000");
        long c = payment("S-000012", personOf(laura), cash, cashBox, monthStart, "1000");
        payment("S-000009", personOf(laura), cash, cashBox, monthStart.minusDays(1), "1000");
        List<long[]> expected = new ArrayList<>(List.of(new long[] {a, 10, today.toEpochDay()},
                new long[] {b, 11, today.toEpochDay()}, new long[] {c, 12, monthStart.toEpochDay()}));
        expected.sort(Comparator.<long[]>comparingLong(x -> -x[2]).thenComparingLong(x -> -x[1]));

        String body = list("");

        assertThat(ids(body, "$.items[*].id")).containsExactly(expected.stream().map(x -> x[0]).toArray(Long[]::new));
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("Detalle de cada cobro: número de recibo, fecha, a nombre de quién, total, medio, cuenta y estado")
    void detalleDeCadaCobro() {
        long id = payment("S-001241", almada, transfer, bank, SEP_1.plusDays(14), "62000.50");

        String item = item(list(SEPTEMBER), id);

        assertThat((String) JsonPath.read(item, "$.receiptNumber")).isEqualTo("S-001241");
        assertThat((String) JsonPath.read(item, "$.paidOn")).isEqualTo("2026-09-15");
        assertThat(((Number) JsonPath.read(item, "$.payer.id")).longValue()).isEqualTo(almada);
        assertThat((String) JsonPath.read(item, "$.payer.name")).contains("Almada");
        assertThat(amount(item, "$.total")).isEqualByComparingTo("62000.50");
        assertThat((String) JsonPath.read(item, "$.paymentMethod.name")).isEqualTo("Transferencia");
        assertThat((String) JsonPath.read(item, "$.financialAccount.name")).isEqualTo("Banco Nación");
        assertThat((String) JsonPath.read(item, "$.status")).isEqualTo("ACTIVE");
        assertThat((Object) JsonPath.read(item, "$.cancellation")).isNull();
    }

    @Test
    @DisplayName("Socios cubiertos: un cobro con cargos de dos socios los muestra a los dos, cada uno una vez")
    void sociosCubiertos() {
        long id = payment("S-001241", almada, cash, cashBox, SEP_1, "30000");
        charge(camila, "10000", id);
        charge(camila, "10000", id);
        charge(laura, "10000", id);

        String item = item(list(SEPTEMBER), id);

        assertThat(ids(item, "$.members[*].id")).containsExactlyInAnyOrder(camila, laura);
        assertThat(JsonPath.<List<Integer>>read(item, "$.members[*].memberNumber")).containsExactlyInAnyOrder(1001, 1002);
    }

    @Test
    @DisplayName("Cobros anulados: muestra que está anulado, con fecha, motivo y quién lo anuló")
    void cobrosAnulados() {
        long id = payment("S-001239", personOf(camila), cash, cashBox, SEP_1, "22000");
        cancel(id, SEP_1.plusDays(2), "Cargado por error");

        String item = item(list(SEPTEMBER), id);

        assertThat((String) JsonPath.read(item, "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(item, "$.cancellation.cancelledOn")).isEqualTo("2026-09-03");
        assertThat((String) JsonPath.read(item, "$.cancellation.reason")).isEqualTo("Cargado por error");
        assertThat(((Number) JsonPath.read(item, "$.cancellation.cancelledBy.id")).longValue()).isEqualTo(staffUser);
    }

    @Test
    @DisplayName("Los anulados siguen figurando: con su número, su fecha y su total originales")
    void losAnuladosSiguenFigurando() {
        long id = payment("S-001239", personOf(camila), cash, cashBox, SEP_1, "22000");
        charge(camila, "22000", id);
        cancel(id, SEP_1.plusDays(2), "Cargado por error");

        String item = item(list(SEPTEMBER), id);

        assertThat((String) JsonPath.read(item, "$.receiptNumber")).isEqualTo("S-001239");
        assertThat((String) JsonPath.read(item, "$.paidOn")).isEqualTo("2026-09-01");
        assertThat(amount(item, "$.total")).isEqualByComparingTo("22000");
    }

    @Test
    @DisplayName("Ver el detalle: cargos con su socio, cheques y, en un anulado, los cargos que cubría y la anulación")
    void verElDetalle() {
        long withCheck = payment("S-001244", personOf(tomas), check, checkWallet, SEP_1, "19900");
        long chargeId = charge(tomas, "19900", withCheck);
        jdbc.update("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, payment_id, "
                + "status) VALUES ('RECEIVED', '4417823', 'Banco Nación', 19900, DATE '2026-09-01', DATE '2026-09-20', ?, "
                + "'IN_PORTFOLIO')", withCheck);
        long cancelled = payment("S-001239", personOf(camila), cash, cashBox, SEP_1, "22000");
        long cancelledCharge = charge(camila, "22000", cancelled);
        cancel(cancelled, SEP_1.plusDays(2), "Cargado por error");

        HttpResponse<String> detail = staff.get(URL + "/" + withCheck);
        HttpResponse<String> cancelledDetail = staff.get(URL + "/" + cancelled);

        assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
        assertThat((String) JsonPath.read(detail.body(), "$.receiptNumber")).isEqualTo("S-001244");
        assertThat(ids(detail.body(), "$.charges[*].id")).containsExactly(chargeId);
        assertThat(((Number) JsonPath.read(detail.body(), "$.charges[0].member.id")).longValue()).isEqualTo(tomas);
        assertThat(amount(detail.body(), "$.charges[0].amount")).isEqualByComparingTo("19900");
        assertThat(JsonPath.<List<String>>read(detail.body(), "$.checks[*].number")).containsExactly("4417823");
        assertThat(JsonPath.<List<String>>read(detail.body(), "$.checks[*].bank")).containsExactly("Banco Nación");
        assertThat(cancelledDetail.statusCode()).as(cancelledDetail.body()).isEqualTo(200);
        assertThat(ids(cancelledDetail.body(), "$.charges[*].id")).containsExactly(cancelledCharge);
        assertThat((String) JsonPath.read(cancelledDetail.body(), "$.cancellation.reason")).isEqualTo("Cargado por error");
    }

    @Test
    @DisplayName("Totales: el total cobrado no cuenta los anulados y se desglosa por medio y por cuenta")
    void totales() {
        payment("S-000001", almada, cash, cashBox, SEP_1, "120000");
        payment("S-000002", almada, transfer, bank, SEP_1, "162000");
        payment("S-000003", almada, transfer, bank, SEP_1.plusDays(1), "60000");
        cancel(payment("S-000004", almada, cash, cashBox, SEP_1, "99000"), SEP_1, "Error");

        String body = list(SEPTEMBER);

        assertThat(amount(body, "$.totals.amount")).isEqualByComparingTo("342000");
        assertThat(amountOf(body, "byPaymentMethod", cash)).isEqualByComparingTo("120000");
        assertThat(amountOf(body, "byPaymentMethod", transfer)).isEqualByComparingTo("222000");
        assertThat(amountOf(body, "byFinancialAccount", cashBox)).isEqualByComparingTo("120000");
        assertThat(amountOf(body, "byFinancialAccount", bank)).isEqualByComparingTo("222000");
    }

    // ------------------------------------------------------------------
    //  Buscar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Buscar por número de recibo: encuentra el cobro, vigente o anulado")
    void buscarPorNumeroDeRecibo() {
        long active = payment("S-001241", almada, cash, cashBox, SEP_1, "1000");
        long cancelled = payment("S-001239", almada, cash, cashBox, SEP_1, "1000");
        payment("S-001240", almada, cash, cashBox, SEP_1, "1000");
        cancel(cancelled, SEP_1, "Error");

        assertThat(ids(list(SEPTEMBER + "&search=S-001241"), "$.items[*].id")).containsExactly(active);
        assertThat(ids(list(SEPTEMBER + "&search=S-001239"), "$.items[*].id")).containsExactly(cancelled);
    }

    @Test
    @DisplayName("Buscar por persona: por apellido, nombre o documento trae los cobros a su nombre y los que cubren sus cargos")
    void buscarPorPersona() {
        long paidByAlmada = payment("S-000001", almada, cash, cashBox, SEP_1, "1000");
        long coveringCamila = payment("S-000002", personOf(tomas), cash, cashBox, SEP_1, "1000");
        charge(camila, "1000", coveringCamila);
        payment("S-000003", personOf(tomas), cash, cashBox, SEP_1, "1000");

        assertThat(ids(list(SEPTEMBER + "&search=Almada"), "$.items[*].id")).containsExactly(paidByAlmada);
        assertThat(ids(list(SEPTEMBER + "&search=Jorge"), "$.items[*].id")).containsExactly(paidByAlmada);
        assertThat(ids(list(SEPTEMBER + "&search=20333444"), "$.items[*].id")).containsExactly(paidByAlmada);
        assertThat(ids(list(SEPTEMBER + "&search=30111222"), "$.items[*].id")).containsExactly(coveringCamila);
    }

    @Test
    @DisplayName("Por qué aparece: PAYER por estar a su nombre, CHARGES por cubrir cargos suyos, BOTH por las dos")
    void porQueAparece() {
        long asPayer = payment("S-000001", personOf(camila), cash, cashBox, SEP_1, "1000");
        charge(tomas, "1000", asPayer);
        long asMember = payment("S-000002", almada, cash, cashBox, SEP_1, "1000");
        charge(camila, "1000", asMember);
        long both = payment("S-000003", personOf(camila), cash, cashBox, SEP_1, "1000");
        charge(camila, "1000", both);

        String body = list(SEPTEMBER + "&search=30111222");

        assertThat((String) JsonPath.read(item(body, asPayer), "$.matchedBy")).isEqualTo("PAYER");
        assertThat((String) JsonPath.read(item(body, asMember), "$.matchedBy")).isEqualTo("CHARGES");
        assertThat((String) JsonPath.read(item(body, both), "$.matchedBy")).isEqualTo("BOTH");
        assertThat((Object) JsonPath.read(item(list(SEPTEMBER), both), "$.matchedBy")).isNull();
    }

    @Test
    @DisplayName("Anulados en la búsqueda: un cobro anulado de otro pagador que cubría cargos del socio aparece, marcado anulado")
    void anuladosEnLaBusqueda() {
        long cancelled = payment("S-001239", almada, cash, cashBox, SEP_1, "22000");
        charge(laura, "22000", cancelled);
        cancel(cancelled, SEP_1.plusDays(1), "Cargado por error");

        String body = list(SEPTEMBER + "&search=31222333");

        assertThat(ids(body, "$.items[*].id")).containsExactly(cancelled);
        assertThat((String) JsonPath.read(item(body, cancelled), "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(item(body, cancelled), "$.matchedBy")).isEqualTo("CHARGES");
    }

    @Test
    @DisplayName("Sin repetidos: el pagador que además es socio cubierto ve el cobro una sola vez")
    void sinRepetidos() {
        long id = payment("S-000001", personOf(camila), cash, cashBox, SEP_1, "1000");
        charge(camila, "1000", id);

        String body = list(SEPTEMBER + "&search=Camila");

        assertThat(ids(body, "$.items[*].id")).containsExactly(id);
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cobro de varios cargos: tres cargos del mismo socio en un cobro, aparece una sola vez")
    void cobroDeVariosCargos() {
        long id = payment("S-000001", almada, cash, cashBox, SEP_1, "3000");
        charge(tomas, "1000", id);
        charge(tomas, "1000", id);
        charge(tomas, "1000", id);

        String body = list(SEPTEMBER + "&search=Ferreyra");

        assertThat(ids(body, "$.items[*].id")).containsExactly(id);
        assertThat(ids(item(body, id), "$.members[*].id")).containsExactly(tomas);
    }

    // ------------------------------------------------------------------
    //  Filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtrar por fechas: solo los cobros con fecha dentro del rango, extremos incluidos")
    void filtrarPorFechas() {
        payment("S-000001", almada, cash, cashBox, LocalDate.of(2026, 9, 4), "1000");
        long first = payment("S-000002", almada, cash, cashBox, LocalDate.of(2026, 9, 5), "1000");
        long last = payment("S-000003", almada, cash, cashBox, LocalDate.of(2026, 9, 10), "1000");
        payment("S-000004", almada, cash, cashBox, LocalDate.of(2026, 9, 11), "1000");

        assertThat(ids(list("from=2026-09-05&to=2026-09-10"), "$.items[*].id")).containsExactlyInAnyOrder(first, last);
    }

    @Test
    @DisplayName("Filtrar por medio de pago: uno o varios medios")
    void filtrarPorMedioDePago() {
        long byCash = payment("S-000001", almada, cash, cashBox, SEP_1, "1000");
        long byTransfer = payment("S-000002", almada, transfer, bank, SEP_1, "1000");
        payment("S-000003", personOf(tomas), check, checkWallet, SEP_1, "1000");

        assertThat(ids(list(SEPTEMBER + "&paymentMethodIds=" + cash), "$.items[*].id")).containsExactly(byCash);
        assertThat(ids(list(SEPTEMBER + "&paymentMethodIds=" + cash + "," + transfer), "$.items[*].id"))
                .containsExactlyInAnyOrder(byCash, byTransfer);
    }

    @Test
    @DisplayName("Filtrar por cuenta: una o varias cuentas")
    void filtrarPorCuenta() {
        long inBox = payment("S-000001", almada, cash, cashBox, SEP_1, "1000");
        long inBank = payment("S-000002", almada, transfer, bank, SEP_1, "1000");
        payment("S-000003", personOf(tomas), check, checkWallet, SEP_1, "1000");

        assertThat(ids(list(SEPTEMBER + "&financialAccountIds=" + bank), "$.items[*].id")).containsExactly(inBank);
        assertThat(ids(list(SEPTEMBER + "&financialAccountIds=" + cashBox + "," + bank), "$.items[*].id"))
                .containsExactlyInAnyOrder(inBox, inBank);
    }

    @Test
    @DisplayName("Filtrar por estado: vigentes o anulados")
    void filtrarPorEstado() {
        long active = payment("S-000001", almada, cash, cashBox, SEP_1, "1000");
        long cancelled = payment("S-000002", almada, cash, cashBox, SEP_1, "1000");
        cancel(cancelled, SEP_1, "Error");

        assertThat(ids(list(SEPTEMBER + "&status=ACTIVE"), "$.items[*].id")).containsExactly(active);
        assertThat(ids(list(SEPTEMBER + "&status=CANCELLED"), "$.items[*].id")).containsExactly(cancelled);
    }

    @Test
    @DisplayName("Filtros combinados: solo los cobros que cumplen todas las condiciones, y los totales responden a ellas")
    void filtrosCombinados() {
        long match = payment("S-000001", almada, transfer, bank, LocalDate.of(2026, 9, 10), "5000");
        payment("S-000002", almada, cash, cashBox, LocalDate.of(2026, 9, 10), "1000");
        payment("S-000003", almada, transfer, bank, LocalDate.of(2026, 9, 20), "1000");
        cancel(payment("S-000004", almada, transfer, bank, LocalDate.of(2026, 9, 10), "1000"), SEP_1.plusDays(10), "Error");
        payment("S-000005", personOf(tomas), transfer, bank, LocalDate.of(2026, 9, 10), "1000");

        String body = list("from=2026-09-05&to=2026-09-15&paymentMethodIds=" + transfer + "&status=ACTIVE&search=Almada");

        assertThat(ids(body, "$.items[*].id")).containsExactly(match);
        assertThat(amount(body, "$.totals.amount")).isEqualByComparingTo("5000");
    }

    @Test
    @DisplayName("Paginación: de a 25, 50 o 100; las páginas se recorren y los totales son de todo lo filtrado")
    void paginacion() {
        for (int i = 1; i <= 30; i++) {
            payment(String.format("S-%06d", i), almada, cash, cashBox, SEP_1.plusDays(i % 28), "1000");
        }

        String first = list(SEPTEMBER + "&page=0&size=25");
        String second = list(SEPTEMBER + "&page=1&size=25");
        String fifty = list(SEPTEMBER + "&page=0&size=50");

        assertThat(JsonPath.<List<Object>>read(first, "$.items")).hasSize(25);
        assertThat(JsonPath.<List<Object>>read(second, "$.items")).hasSize(5);
        assertThat(ids(first, "$.items[*].id")).doesNotContainAnyElementsOf(ids(second, "$.items[*].id"));
        assertThat(((Number) JsonPath.read(first, "$.total")).intValue()).isEqualTo(30);
        assertThat(amount(first, "$.totals.amount")).isEqualByComparingTo("30000");
        assertThat(amount(second, "$.totals.amount")).isEqualByComparingTo("30000");
        assertThat(JsonPath.<List<Object>>read(fifty, "$.items")).hasSize(30);
    }

    @Test
    @DisplayName("Sin resultados: lista vacía, total 0 y totales en cero")
    void sinResultados() {
        payment("S-000001", almada, cash, cashBox, SEP_1, "1000");

        String body = list(SEPTEMBER + "&search=Inexistente");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isZero();
        assertThat(amount(body, "$.totals.amount")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Exportar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Exportar a Excel: los mismos cobros, los filtros y los totales; los importes son números con miles y dos decimales")
    void exportarAExcel() throws IOException {
        payment("S-001241", almada, transfer, bank, SEP_1, "1234567.50");
        long camilaPayment = payment("S-001242", personOf(camila), cash, cashBox, SEP_1.plusDays(1), "62000");
        charge(camila, "62000", camilaPayment);
        payment("S-001243", almada, cash, cashBox, LocalDate.of(2026, 10, 2), "5000");

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx&" + SEPTEMBER);

        assertThat(file.statusCode()).isEqualTo(200);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            Sheet sheet = workbook.getSheetAt(0);
            String text = text(workbook);
            assertThat(text).contains("S-001241", "S-001242", "01/09/2026", "30/09/2026", "Almada", "Sosa")
                    .doesNotContain("S-001243");
            Cell amountCell = numericCellIn(rowWith(sheet, "S-001241"));
            assertThat(amountCell.getNumericCellValue()).isEqualTo(1234567.50);
            assertThat(amountCell.getCellStyle().getDataFormatString()).contains("#,##0").contains(".00");
            Row total = totalRow(workbook);
            assertThat(numericCellIn(total).getNumericCellValue()).isEqualTo(1296567.50);
        }
    }

    @Test
    @DisplayName("Exportar a PDF: nombre del club, fecha de emisión, filtros, cobros y totales")
    void exportarAPdf() throws IOException {
        payment("S-001241", almada, transfer, bank, SEP_1, "62000");
        payment("S-001242", personOf(camila), cash, cashBox, SEP_1.plusDays(1), "38000");

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=pdf&" + SEPTEMBER);

        assertThat(file.statusCode()).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text.toLowerCase()).contains("centro blanco y negro");
            assertThat(text).contains(today.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), "01/09/2026",
                    "30/09/2026", "S-001241", "S-001242", "100.000");
        }
    }

    @Test
    @DisplayName("Los anulados en la exportación: figuran como anulados y no suman en los totales")
    void losAnuladosEnLaExportacion() throws IOException {
        payment("S-001241", almada, cash, cashBox, SEP_1, "62000");
        cancel(payment("S-001239", almada, cash, cashBox, SEP_1, "99000"), SEP_1, "Error");
        Downloader downloader = new Downloader("secretaria@gmail.com");

        HttpResponse<byte[]> xlsx = downloader.get(URL + "/export?format=xlsx&" + SEPTEMBER);
        HttpResponse<byte[]> pdf = downloader.get(URL + "/export?format=pdf&" + SEPTEMBER);

        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx.body()))) {
            Sheet sheet = workbook.getSheetAt(0);
            assertThat(text(rowWith(sheet, "S-001239"))).contains("Anulado");
            assertThat(numericCellIn(totalRow(workbook)).getNumericCellValue()).isEqualTo(62000);
        }
        try (PDDocument document = Loader.loadPDF(pdf.body())) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("S-001239", "Anulado");
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada y permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de listar, buscar, ver el detalle y exportar, cobros y cargos quedan iguales")
    void consultarNoModifica() {
        long id = payment("S-001241", almada, cash, cashBox, SEP_1, "1000");
        charge(camila, "1000", id);
        cancel(payment("S-001239", almada, cash, cashBox, SEP_1, "1000"), SEP_1, "Error");
        List<Map<String, Object>> payments = jdbc.queryForList("SELECT * FROM payments ORDER BY id");
        List<Map<String, Object>> charges = jdbc.queryForList("SELECT * FROM charges ORDER BY id");

        list("");
        list(SEPTEMBER + "&search=Sosa&status=ACTIVE");
        staff.get(URL + "/" + id);
        new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx&" + SEPTEMBER);

        assertThat(jdbc.queryForList("SELECT * FROM payments ORDER BY id")).isEqualTo(payments);
        assertThat(jdbc.queryForList("SELECT * FROM charges ORDER BY id")).isEqualTo(charges);
    }

    @Test
    @DisplayName("Secretaría, administrador y contador ven y exportan; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        long id = payment("S-001241", almada, cash, cashBox, SEP_1, "1000");
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            assertThat(client.get(URL + "?" + SEPTEMBER).statusCode()).as(role).isEqualTo(200);
            assertThat(client.get(URL + "/" + id).statusCode()).as(role).isEqualTo(200);
            assertThat(new Downloader(email).get(URL + "/export?format=pdf&" + SEPTEMBER).statusCode()).as(role)
                    .isEqualTo(200);
        }
        for (String role : List.of("GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.get(URL + "?" + SEPTEMBER), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/" + id), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/export?format=pdf&" + SEPTEMBER), 403, "FORBIDDEN");
        }
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtros inválidos: fecha mal escrita, estado desconocido, tamaño de página no admitido o formato desconocido responden VALIDATION_ERROR")
    void filtrosInvalidos() {
        Errors.verify(staff.get(URL + "?from=2026-13-01"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?status=PAID"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?size=10"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "/export?format=docx"), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("Cobro inexistente: el detalle responde PAYMENT_NOT_FOUND")
    void cobroInexistente() {
        Errors.verify(staff.get(URL + "/99999"), 404, "PAYMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: el listado y el detalle responden 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(URL + "/1"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private String list(String query) {
        HttpResponse<String> response = staff.get(URL + (query.isEmpty() ? "" : "?" + query));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    /** El ítem del listado con ese id, como JSON. */
    private static String item(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$.items[?(@.id == " + id + ")]");
        assertThat(found).as("el cobro %d en el listado", id).hasSize(1);
        return com.jayway.jsonpath.JsonPath.parse(found.get(0)).jsonString();
    }

    private static List<Long> ids(String body, String path) {
        List<Number> ids = JsonPath.read(body, path);
        return ids.stream().map(Number::longValue).toList();
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    private static BigDecimal amountOf(String body, String breakdown, long id) {
        List<Object> found = JsonPath.read(body, "$.totals." + breakdown + "[?(@.id == " + id + ")].amount");
        assertThat(found).as("%s %d", breakdown, id).hasSize(1);
        return new BigDecimal(found.get(0).toString());
    }

    /** El texto de todas las hojas del libro: los filtros y los totales pueden estar en cualquiera. */
    private static String text(Workbook workbook) {
        StringBuilder text = new StringBuilder();
        for (Sheet sheet : workbook) {
            text.append(text(sheet));
        }
        return text.toString();
    }

    /**
     * La fila del total cobrado, en cualquier hoja: una celda de texto que empieza con «Total» y al lado un número.
     * Así no se confunde con el encabezado de la columna «Total».
     */
    private static Row totalRow(Workbook workbook) {
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                boolean label = false;
                boolean number = false;
                for (Cell cell : row) {
                    label |= cell.getCellType() == CellType.STRING && cell.getStringCellValue().trim().startsWith("Total");
                    number |= cell.getCellType() == CellType.NUMERIC;
                }
                if (label && number) {
                    return row;
                }
            }
        }
        throw new AssertionError("No hay ninguna fila de total con un importe numérico");
    }

    private static String text(Sheet sheet) {
        StringBuilder text = new StringBuilder();
        for (Row row : sheet) {
            text.append(text(row)).append('\n');
        }
        return text.toString();
    }

    private static String text(Row row) {
        DataFormatter formatter = new DataFormatter();
        StringBuilder text = new StringBuilder();
        for (Cell cell : row) {
            text.append(formatter.formatCellValue(cell)).append(' ');
        }
        return text.toString();
    }

    private static Row rowWith(Sheet sheet, String content) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (cell.getCellType() == CellType.STRING && cell.getStringCellValue().contains(content)) {
                    return row;
                }
            }
        }
        throw new AssertionError("No hay ninguna fila con «" + content + "»");
    }

    /** La última celda numérica de la fila: el importe (o el total). */
    private static Cell numericCellIn(Row row) {
        Cell last = null;
        for (Cell cell : row) {
            if (cell.getCellType() == CellType.NUMERIC) {
                last = cell;
            }
        }
        assertThat(last).as("una celda numérica en la fila").isNotNull();
        return last;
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

    private long person(String firstName, String lastName, String document) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_number, birth_date) "
                + "VALUES (?, ?, ?, DATE '1985-04-10') RETURNING id", Long.class, firstName, lastName, document);
    }

    private long member(String firstName, String lastName, String document, int number) {
        long person = person(firstName, lastName, document);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, number, category);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private long payment(String receipt, Long payer, long method, long financial, LocalDate paidOn, String total) {
        return jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "RETURNING id", Long.class, receipt, payer, method, financial, Date.valueOf(paidOn),
                new BigDecimal(total), staffUser);
    }

    /** Un cargo de septiembre del socio; si va con cobro, queda pagado por él. */
    private long charge(long memberId, String amount, Long paymentId) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status, payment_id) "
                + "VALUES (?, ?, ?, 'OTHER', ?, 'Cuota septiembre', ?, ?, ?::charge_status, ?) RETURNING id", Long.class,
                period, memberId, personOf(memberId), concept, new BigDecimal(amount), incomeAccount,
                paymentId == null ? "PENDING" : "PAID", paymentId);
    }

    /** Anula el cobro como lo haría la anulación: guarda sus cargos y los deja pendientes. */
    private void cancel(long paymentId, LocalDate on, String reason) {
        jdbc.update("INSERT INTO cancelled_payment_charges (payment_id, charge_id, amount) "
                + "SELECT payment_id, id, amount FROM charges WHERE payment_id = ?", paymentId);
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE payment_id = ?", paymentId);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = ?, "
                + "cancelled_by_user_id = ? WHERE id = ?", Date.valueOf(on), reason, staffUser, paymentId);
    }

    /** Un navegador que descarga archivos: el cliente de soporte lee las respuestas como texto. */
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
