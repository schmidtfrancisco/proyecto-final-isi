package ar.org.centroblancoynegro.gestion.evaluacion.us76;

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
 * Tests ocultos de la US-76 · Ver y buscar cheques.
 *
 * Son de caja negra: los cheques y los movimientos de los que salen (cobros,
 * ingresos varios, gastos y depósitos) se cargan con SQL directo; el listado,
 * el detalle y la exportación se piden por HTTP.
 *
 * Datos base: la caja, la cartera de cheques y el Banco Nación; el medio de
 * pago Cheque; una cuenta de ingresos y una de gastos.
 *
 * Las acciones del menú «···», la selección para depositar, que no se pueda
 * editar ni anular un cheque suelto y la leyenda del detalle van en la lista de
 * verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-76 · Ver y buscar cheques")
class US76VerYBuscarChequesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/checks";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long incomeAccount;

    long expenseAccount;

    long wallet;

    long bank;

    long cheque;

    long peralta;

    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, financial_accounts, payment_methods, payments, "
                + "cash_transactions, account_transfers, checks, third_parties RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE; el PDF necesita el nombre del club.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = account("4.1.9.01.001", "Ingresos varios", "INCOME");
        expenseAccount = account("5.1.1.01.001", "Mantenimiento", "EXPENSE");
        wallet = financialAccount("CARTERA", "Cheques en cartera", "CHECKS", account("1.1.1.03.001", "Valores", "ASSET"));
        bank = financialAccount("BNA", "Banco Nación", "BANK", account("1.1.1.02.001", "Banco Nación", "ASSET"));
        cheque = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('CHECK', 'Cheque', 'CHECKS', true) RETURNING id", Long.class);
        peralta = jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_number) "
                + "VALUES ('Juana', 'Peralta', '30111222') RETURNING id", Long.class);
        nextReceipt = 1;
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: sin filtros trae solo los en cartera y depositados, del más próximo a vencer al más lejano")
    void listado() {
        long later = received("1003", "Banco Galicia", "1000", today.plusDays(30)).save();
        long deposited = received("1001", "Banco Galicia", "1000", today.plusDays(5)).deposited(today).save();
        long sooner = received("1002", "Banco Galicia", "1000", today.minusDays(2)).save();
        long sameDay = received("1004", "Banco Galicia", "1000", today.plusDays(5)).save();
        received("1005", "Banco Galicia", "1000", today.plusDays(1)).deposited(today).cleared().save();
        received("1006", "Banco Galicia", "1000", today.plusDays(1)).cancelled().save();
        issued("2001", "1000", today.plusDays(1)).save();

        String body = list("");

        assertThat(ids(body)).containsExactly(sooner, deposited, sameDay, later);
    }

    @Test
    @DisplayName("Detalle de un cheque: dirección, número, banco, importe, emisión, pago, electrónico, librador y estado")
    void detalleDeUnCheque() {
        long withIssuer = received("4521", "Banco Nación", "8500.50", LocalDate.of(2026, 9, 10))
                .issued(LocalDate.of(2026, 9, 1)).issuer("Rodrigo Sosa Bianchi", "20-28456123-4").save();
        long electronic = received("5562", "Banco Santander", "22000", today.plusDays(3)).electronic().save();

        String body = detail(withIssuer);
        assertThat((String) JsonPath.read(body, "$.direction")).isEqualTo("RECEIVED");
        assertThat((String) JsonPath.read(body, "$.number")).isEqualTo("4521");
        assertThat((String) JsonPath.read(body, "$.bank")).isEqualTo("Banco Nación");
        assertThat(amount(body, "$.amount")).isEqualByComparingTo("8500.50");
        assertThat((String) JsonPath.read(body, "$.issueDate")).isEqualTo("2026-09-01");
        assertThat((String) JsonPath.read(body, "$.dueDate")).isEqualTo("2026-09-10");
        assertThat((Boolean) JsonPath.read(body, "$.electronic")).isFalse();
        assertThat((String) JsonPath.read(body, "$.issuer.name")).isEqualTo("Rodrigo Sosa Bianchi");
        assertThat((String) JsonPath.read(body, "$.issuer.taxId")).isEqualTo("20-28456123-4");
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("IN_PORTFOLIO");

        String other = detail(electronic);
        assertThat((Boolean) JsonPath.read(other, "$.electronic")).isTrue();
        assertThat((Object) JsonPath.read(other, "$.issuer")).isNull();
    }

    @Test
    @DisplayName("De dónde vino: cobro con su recibo y pagador, ingreso vario y gasto con su contraparte; el detalle suma la fecha")
    void deDondeVino() {
        long fromPayment = received("4521", "Banco Nación", "8500", today.plusDays(3)).save();
        long fromIncome = received("0087", "Banco Provincia", "45000", today.plusDays(4))
                .fromIncome(today.minusDays(6), null, "Liga Amateur Sur").save();
        long fromExpense = issued("1203", "32000", today.plusDays(5))
                .fromExpense(today.minusDays(4), thirdParty("Ferretería Ríos")).save();

        String body = list("status=IN_PORTFOLIO");

        String payment = item(body, fromPayment);
        assertThat((String) JsonPath.read(payment, "$.origin.type")).isEqualTo("PAYMENT");
        assertThat((String) JsonPath.read(payment, "$.origin.receiptNumber")).isEqualTo(receiptOf(fromPayment));
        assertThat((String) JsonPath.read(payment, "$.origin.counterparty")).contains("Peralta");
        String income = item(body, fromIncome);
        assertThat((String) JsonPath.read(income, "$.origin.type")).isEqualTo("INCOME");
        assertThat((String) JsonPath.read(income, "$.origin.counterparty")).isEqualTo("Liga Amateur Sur");
        String expense = item(list("status=DELIVERED"), fromExpense);
        assertThat((String) JsonPath.read(expense, "$.origin.type")).isEqualTo("EXPENSE");
        assertThat((String) JsonPath.read(expense, "$.origin.counterparty")).isEqualTo("Ferretería Ríos");

        assertThat((String) JsonPath.read(detail(fromPayment), "$.origin.date"))
                .isEqualTo(paidOn(fromPayment).toString());
        assertThat((String) JsonPath.read(detail(fromIncome), "$.origin.date")).isEqualTo(today.minusDays(6).toString());
        assertThat((String) JsonPath.read(detail(fromExpense), "$.origin.date")).isEqualTo(today.minusDays(4).toString());
        assertThat((Object) JsonPath.read(detail(fromPayment), "$.destination")).isNull();
    }

    @Test
    @DisplayName("Adónde fue: un cheque endosado muestra en el detalle el gasto al que fue, con su fecha y su proveedor")
    void adondeFue() {
        long endorsed = received("5562", "Banco Santander", "22000", today.plusDays(3))
                .endorsedTo(today.minusDays(1), thirdParty("Distribuidora del Sur")).save();

        String body = detail(endorsed);

        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("ENDORSED");
        assertThat((String) JsonPath.read(body, "$.origin.type")).isEqualTo("PAYMENT");
        assertThat((String) JsonPath.read(body, "$.destination.type")).isEqualTo("EXPENSE");
        assertThat((String) JsonPath.read(body, "$.destination.date")).isEqualTo(today.minusDays(1).toString());
        assertThat((String) JsonPath.read(body, "$.destination.counterparty")).isEqualTo("Distribuidora del Sur");
    }

    @Test
    @DisplayName("Cheque depositado: depositado y acreditado muestran la cuenta y la fecha del depósito; en cartera, ninguna")
    void chequeDepositado() {
        long deposited = received("0087", "Banco Provincia", "45000", today.plusDays(2))
                .deposited(today.minusDays(3)).save();
        long cleared = received("2210", "Banco Galicia", "19400", today.minusDays(5))
                .deposited(today.minusDays(6)).cleared().save();
        long inPortfolio = received("4521", "Banco Nación", "8500", today.plusDays(4)).save();

        String body = list("status=DEPOSITED&status=CLEARED&status=IN_PORTFOLIO");

        for (long id : List.of(deposited, cleared)) {
            String item = item(body, id);
            assertThat((String) JsonPath.read(item, "$.deposit.account.name")).isEqualTo("Banco Nación");
            assertThat(((Number) JsonPath.read(item, "$.deposit.account.id")).longValue()).isEqualTo(bank);
        }
        assertThat((String) JsonPath.read(item(body, deposited), "$.deposit.date")).isEqualTo(today.minusDays(3).toString());
        assertThat((String) JsonPath.read(item(body, cleared), "$.deposit.date")).isEqualTo(today.minusDays(6).toString());
        assertThat((Object) JsonPath.read(item(body, inPortfolio), "$.deposit")).isNull();
    }

    @Test
    @DisplayName("Cheque rechazado: muestra el motivo del rechazo")
    void chequeRechazado() {
        long rejected = received("7715", "Banco Macro", "15000", today.minusDays(3))
                .deposited(today.minusDays(4)).rejected("Sin fondos suficientes").save();

        String body = list("status=REJECTED");

        assertThat((String) JsonPath.read(item(body, rejected), "$.status")).isEqualTo("REJECTED");
        assertThat((String) JsonPath.read(item(body, rejected), "$.rejectionReason")).isEqualTo("Sin fondos suficientes");
    }

    @Test
    @DisplayName("Cheque sin efecto: figura con estado CANCELLED y no se cuenta en los totales")
    void chequeSinEfecto() {
        long cancelled = received("1202", "Banco Nación", "99000", today.plusDays(2)).cancelled().save();
        received("1203", "Banco Nación", "1000", today.plusDays(2)).save();

        String body = list("status=CANCELLED&status=IN_PORTFOLIO");

        assertThat((String) JsonPath.read(item(body, cancelled), "$.status")).isEqualTo("CANCELLED");
        assertThat(((Number) JsonPath.read(body, "$.totals.count")).intValue()).isEqualTo(1);
        assertThat(amount(body, "$.totals.received")).isEqualByComparingTo("1000");
    }

    @Test
    @DisplayName("Próximos a vencer: en cartera vencido o con pago dentro de 7 días se marca; a 8 días o depositado, no")
    void proximosAVencer() {
        long overdue = received("1001", "Banco Galicia", "1000", today.minusDays(1)).save();
        long dueToday = received("1002", "Banco Galicia", "1000", today).save();
        long inSeven = received("1003", "Banco Galicia", "1000", today.plusDays(7)).save();
        long inEight = received("1004", "Banco Galicia", "1000", today.plusDays(8)).save();
        long deposited = received("1005", "Banco Galicia", "1000", today.minusDays(1)).deposited(today).save();

        String body = list("");

        assertThat(dueSoon(body, overdue)).isTrue();
        assertThat(dueSoon(body, dueToday)).isTrue();
        assertThat(dueSoon(body, inSeven)).isTrue();
        assertThat(dueSoon(body, inEight)).isFalse();
        assertThat(dueSoon(body, deposited)).isFalse();
    }

    @Test
    @DisplayName("Totales: cuántos son y la suma de recibidos y de emitidos por separado, del listado filtrado y sin los sin efecto")
    void totales() {
        received("1001", "Banco Galicia", "1000.50", today.plusDays(1)).save();
        received("1002", "Banco Galicia", "2000", today.plusDays(2)).deposited(today).save();
        received("1003", "Banco Galicia", "500", today.plusDays(3)).cancelled().save();
        received("1004", "Banco Galicia", "7000", today.plusDays(3)).deposited(today).cleared().save();
        issued("2001", "4000", today.plusDays(4)).save();
        issued("2002", "800", today.plusDays(5)).cancelled().save();

        String all = list("status=IN_PORTFOLIO&status=DEPOSITED&status=CLEARED&status=DELIVERED&status=CANCELLED");
        assertThat(((Number) JsonPath.read(all, "$.totals.count")).intValue()).isEqualTo(4);
        assertThat(amount(all, "$.totals.received")).isEqualByComparingTo("10000.50");
        assertThat(amount(all, "$.totals.issued")).isEqualByComparingTo("4000");

        String defaults = list("");
        assertThat(((Number) JsonPath.read(defaults, "$.totals.count")).intValue()).isEqualTo(2);
        assertThat(amount(defaults, "$.totals.received")).isEqualByComparingTo("3000.50");
        assertThat(amount(defaults, "$.totals.issued")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Paginación: de a 25, 50 o 100; las páginas no se repiten y los totales son de todo lo filtrado")
    void paginacion() {
        for (int i = 1; i <= 30; i++) {
            received(String.valueOf(3000 + i), "Banco Galicia", "1000", today.plusDays(i % 3)).save();
        }

        String first = list("page=0&size=25");
        String second = list("page=1&size=25");
        String fifty = list("page=0&size=50");

        assertThat(JsonPath.<List<Object>>read(first, "$.items")).hasSize(25);
        assertThat(JsonPath.<List<Object>>read(second, "$.items")).hasSize(5);
        assertThat(ids(first)).doesNotContainAnyElementsOf(ids(second));
        assertThat(((Number) JsonPath.read(first, "$.total")).intValue()).isEqualTo(30);
        assertThat(amount(first, "$.totals.received")).isEqualByComparingTo("30000");
        assertThat(amount(second, "$.totals.received")).isEqualByComparingTo("30000");
        assertThat(JsonPath.<List<Object>>read(fifty, "$.items")).hasSize(30);
    }

    // ------------------------------------------------------------------
    //  Buscar y filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Buscar por texto: por parte del número, del banco o del librador, en cualquier estado")
    void buscarPorTexto() {
        long byNumber = received("44178230", "Banco Nación", "1000", today.plusDays(1)).deposited(today).cleared().save();
        long byBank = received("1001", "Banco Credicoop", "1000", today.plusDays(2)).cancelled().save();
        long byIssuer = received("1002", "Banco Galicia", "1000", today.plusDays(3))
                .issuer("Ledesma Construcciones", "30-71234567-8").save();
        received("1003", "Banco Galicia", "1000", today.plusDays(4)).save();

        assertThat(ids(list("search=1782"))).containsExactly(byNumber);
        assertThat(ids(list("search=credicoop"))).containsExactly(byBank);
        assertThat(ids(list("search=ledesma"))).containsExactly(byIssuer);
    }

    @Test
    @DisplayName("Buscar con estados elegidos: si elegí estados, la búsqueda se limita a ellos")
    void buscarConEstadosElegidos() {
        long cleared = received("5001", "Banco Nación", "1000", today.plusDays(1)).deposited(today).cleared().save();
        received("5002", "Banco Nación", "1000", today.plusDays(2)).save();

        assertThat(ids(list("search=500&status=CLEARED"))).containsExactly(cleared);
    }

    @Test
    @DisplayName("Filtrar por estado: con uno o varios estados, solo los cheques en esos estados")
    void filtrarPorEstado() {
        long inPortfolio = received("1001", "Banco Galicia", "1000", today.plusDays(1)).save();
        long rejected = received("1002", "Banco Galicia", "1000", today.plusDays(2))
                .deposited(today).rejected("Sin fondos").save();
        long endorsed = received("1003", "Banco Galicia", "1000", today.plusDays(3))
                .endorsedTo(today, thirdParty("Corralón Norte")).save();
        received("1004", "Banco Galicia", "1000", today.plusDays(4)).deposited(today).save();

        assertThat(ids(list("status=REJECTED"))).containsExactly(rejected);
        assertThat(ids(list("status=IN_PORTFOLIO&status=ENDORSED"))).containsExactlyInAnyOrder(inPortfolio, endorsed);
    }

    @Test
    @DisplayName("Filtrar por dirección: recibidos o emitidos")
    void filtrarPorDireccion() {
        long received = received("1001", "Banco Galicia", "1000", today.plusDays(1)).save();
        long issued = issued("2001", "1000", today.plusDays(2)).save();
        String all = "&status=IN_PORTFOLIO&status=DELIVERED";

        assertThat(ids(list("direction=RECEIVED" + all))).containsExactly(received);
        assertThat(ids(list("direction=ISSUED" + all))).containsExactly(issued);
    }

    @Test
    @DisplayName("Filtrar por fecha de pago: solo los que vencen en el rango, con las dos fechas incluidas")
    void filtrarPorFechaDePago() {
        LocalDate from = today.plusDays(10);
        LocalDate to = today.plusDays(20);
        received("1001", "Banco Galicia", "1000", from.minusDays(1)).save();
        long first = received("1002", "Banco Galicia", "1000", from).save();
        long middle = received("1003", "Banco Galicia", "1000", from.plusDays(5)).save();
        long last = received("1004", "Banco Galicia", "1000", to).save();
        received("1005", "Banco Galicia", "1000", to.plusDays(1)).save();

        assertThat(ids(list("dueFrom=" + from + "&dueTo=" + to))).containsExactly(first, middle, last);
    }

    @Test
    @DisplayName("Filtros combinados: solo los cheques que cumplen todas las condiciones")
    void filtrosCombinados() {
        LocalDate from = today.plusDays(10);
        long match = received("7001", "Banco Nación", "1000", from).save();
        received("7002", "Banco Nación", "1000", from).deposited(today).save();
        received("7003", "Banco Nación", "1000", from.plusDays(30)).save();
        issued("7004", "1000", from).save();
        received("8001", "Banco Nación", "1000", from).save();

        String body = list("search=700&status=IN_PORTFOLIO&status=DELIVERED&direction=RECEIVED&dueFrom=" + from
                + "&dueTo=" + from.plusDays(5));

        assertThat(ids(body)).containsExactly(match);
    }

    @Test
    @DisplayName("Sin resultados: lista vacía, total 0 y totales en cero")
    void sinResultados() {
        received("1001", "Banco Galicia", "1000", today.plusDays(1)).save();

        String body = list("search=Inexistente");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(body, "$.totals.count")).intValue()).isZero();
        assertThat(amount(body, "$.totals.received")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.totals.issued")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Exportar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Exportar a Excel: los mismos cheques que el filtro y los importes como números con miles y dos decimales")
    void exportarAExcel() throws IOException {
        received("4521", "Banco Nación", "1234567.50", today.plusDays(1)).save();
        received("3390", "Banco Provincia", "4300", today.plusDays(2)).save();
        issued("1203", "32000", today.plusDays(3)).save();

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com")
                .get(URL + "/export?format=xlsx&direction=RECEIVED");

        assertThat(file.statusCode()).isEqualTo(200);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            assertThat(text(workbook)).contains("4521", "3390", "Banco Nación").doesNotContain("1203");
            Cell amountCell = numericCellIn(rowWith(workbook, "4521"));
            assertThat(amountCell.getNumericCellValue()).isEqualTo(1234567.50);
            assertThat(amountCell.getCellStyle().getDataFormatString()).contains("#,##0").contains(".00");
        }
    }

    @Test
    @DisplayName("Exportar a PDF: los mismos cheques que el filtro")
    void exportarAPdf() throws IOException {
        received("4521", "Banco Nación", "8500", today.plusDays(1)).save();
        received("3390", "Banco Provincia", "4300", today.plusDays(2)).save();
        received("6128", "Banco Credicoop", "18000", today.plusDays(3)).deposited(today).save();

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com")
                .get(URL + "/export?format=pdf&status=IN_PORTFOLIO");

        assertThat(file.statusCode()).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).contains("4521", "3390").doesNotContain("6128");
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada y permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de listar, buscar, ver el detalle y exportar, cheques y movimientos quedan iguales")
    void consultarNoModifica() {
        long id = received("4521", "Banco Nación", "8500", today.minusDays(1)).save();
        received("0087", "Banco Provincia", "45000", today.plusDays(2)).deposited(today).save();
        List<Map<String, Object>> checks = jdbc.queryForList("SELECT * FROM checks ORDER BY id");
        List<Map<String, Object>> transfers = jdbc.queryForList("SELECT * FROM account_transfers ORDER BY id");
        List<Map<String, Object>> payments = jdbc.queryForList("SELECT * FROM payments ORDER BY id");

        list("");
        list("search=45&status=IN_PORTFOLIO&direction=RECEIVED");
        staff.get(URL + "/" + id);
        new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx");

        assertThat(jdbc.queryForList("SELECT * FROM checks ORDER BY id")).isEqualTo(checks);
        assertThat(jdbc.queryForList("SELECT * FROM account_transfers ORDER BY id")).isEqualTo(transfers);
        assertThat(jdbc.queryForList("SELECT * FROM payments ORDER BY id")).isEqualTo(payments);
    }

    @Test
    @DisplayName("Secretaría, administrador y contador ven y exportan; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        long id = received("4521", "Banco Nación", "8500", today.plusDays(1)).save();
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            assertThat(client.get(URL).statusCode()).as(role).isEqualTo(200);
            assertThat(client.get(URL + "/" + id).statusCode()).as(role).isEqualTo(200);
            assertThat(new Downloader(email).get(URL + "/export?format=xlsx").statusCode()).as(role).isEqualTo(200);
        }
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.get(URL), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/" + id), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/export?format=pdf"), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Filtros inválidos: estado, dirección, tamaño de página, formato o rango invertido responden VALIDATION_ERROR")
    void filtrosInvalidos() {
        assertThat(invalidFields("status=PERDIDO")).contains("status");
        assertThat(invalidFields("direction=AMBOS")).contains("direction");
        assertThat(invalidFields("size=30")).contains("size");
        assertThat(invalidFields("dueFrom=" + today.plusDays(5) + "&dueTo=" + today)).containsAnyOf("dueFrom", "dueTo");
        HttpResponse<String> format = staff.get(URL + "/export?format=csv");
        Errors.verify(format, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(format.body(), "$.details.fields")).contains("format");
    }

    @Test
    @DisplayName("Cheque inexistente: el detalle responde CHECK_NOT_FOUND")
    void chequeInexistente() {
        Errors.verify(staff.get(URL + "/99999"), 404, "CHECK_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(URL + "/1"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de HTTP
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

    private String detail(long id) {
        HttpResponse<String> response = staff.get(URL + "/" + id);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private List<String> invalidFields(String query) {
        HttpResponse<String> response = staff.get(URL + "?" + query);
        Errors.verify(response, 400, "VALIDATION_ERROR");
        return JsonPath.read(response.body(), "$.details.fields");
    }

    /** El ítem del listado con ese id, como JSON. */
    private static String item(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$.items[?(@.id == " + id + ")]");
        assertThat(found).as("el cheque %d en el listado", id).hasSize(1);
        return JsonPath.parse(found.get(0)).jsonString();
    }

    private static List<Long> ids(String body) {
        List<Number> ids = JsonPath.read(body, "$.items[*].id");
        return ids.stream().map(Number::longValue).toList();
    }

    private static boolean dueSoon(String body, long id) {
        return JsonPath.read(item(body, id), "$.dueSoon");
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    // ------------------------------------------------------------------
    //  Ayudas de Excel
    // ------------------------------------------------------------------

    private static String text(Workbook workbook) {
        DataFormatter formatter = new DataFormatter();
        StringBuilder text = new StringBuilder();
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    text.append(formatter.formatCellValue(cell)).append(' ');
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    /** La fila, en cualquier hoja, con una celda que contiene ese texto (el número de cheque puede venir como número). */
    private static Row rowWith(Workbook workbook, String content) {
        DataFormatter formatter = new DataFormatter();
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (formatter.formatCellValue(cell).trim().equals(content)
                            || (cell.getCellType() == CellType.STRING && cell.getStringCellValue().contains(content))) {
                        return row;
                    }
                }
            }
        }
        throw new AssertionError("No hay ninguna fila con «" + content + "»");
    }

    /** La celda numérica con el valor más alto de la fila: el importe (no la fecha ni el número de cheque). */
    private static Cell numericCellIn(Row row) {
        Cell found = null;
        for (Cell cell : row) {
            if (cell.getCellType() == CellType.NUMERIC
                    && !org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell)
                    && cell.getCellStyle().getDataFormatString().contains("0.00")) {
                found = cell;
            }
        }
        assertThat(found).as("una celda de importe con decimales en la fila").isNotNull();
        return found;
    }

    // ------------------------------------------------------------------
    //  Ayudas de datos
    // ------------------------------------------------------------------

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type, accountId);
    }

    private long thirdParty(String legalName) {
        return jdbc.queryForObject("INSERT INTO third_parties (legal_name) VALUES (?) RETURNING id", Long.class, legalName);
    }

    private String receiptOf(long checkId) {
        return jdbc.queryForObject("SELECT p.receipt_number FROM checks c JOIN payments p ON p.id = c.payment_id "
                + "WHERE c.id = ?", String.class, checkId);
    }

    private LocalDate paidOn(long checkId) {
        return jdbc.queryForObject("SELECT p.paid_on FROM checks c JOIN payments p ON p.id = c.payment_id "
                + "WHERE c.id = ?", Date.class, checkId).toLocalDate();
    }

    /** Un cheque recibido; por defecto entra por un cobro de Juana Peralta de hace 10 días y queda en cartera. */
    private CheckRow received(String number, String bank, String amount, LocalDate due) {
        return new CheckRow("RECEIVED", number, bank, amount, due);
    }

    /** Un cheque emitido por un gasto a «Proveedor genérico», entregado. */
    private CheckRow issued(String number, String amount, LocalDate due) {
        return new CheckRow("ISSUED", number, "Banco Nación", amount, due);
    }

    /** Arma un cheque con su movimiento de entrada, de salida y su depósito, y lo guarda con save(). */
    private final class CheckRow {

        private final String direction;
        private final String number;
        private final String bankName;
        private final BigDecimal amount;
        private final LocalDate due;
        private LocalDate issue;
        private boolean electronic;
        private String issuerName;
        private String issuerTaxId;
        private String status;
        private LocalDate incomeOn;
        private Long incomeParty;
        private String incomePartyName;
        private LocalDate expenseOn;
        private Long expenseParty;
        private LocalDate depositOn;
        private String rejection;
        private String cancellation;

        CheckRow(String direction, String number, String bankName, String amount, LocalDate due) {
            this.direction = direction;
            this.number = number;
            this.bankName = bankName;
            this.amount = new BigDecimal(amount);
            this.due = due;
            this.issue = due.minusDays(30);
            this.status = direction.equals("RECEIVED") ? "IN_PORTFOLIO" : "DELIVERED";
        }

        CheckRow issued(LocalDate on) {
            issue = on;
            return this;
        }

        CheckRow electronic() {
            electronic = true;
            return this;
        }

        CheckRow issuer(String name, String taxId) {
            issuerName = name;
            issuerTaxId = taxId;
            return this;
        }

        CheckRow fromIncome(LocalDate on, Long party, String partyName) {
            incomeOn = on;
            incomeParty = party;
            incomePartyName = partyName;
            return this;
        }

        CheckRow fromExpense(LocalDate on, long party) {
            expenseOn = on;
            expenseParty = party;
            return this;
        }

        CheckRow endorsedTo(LocalDate on, long party) {
            expenseOn = on;
            expenseParty = party;
            status = "ENDORSED";
            return this;
        }

        CheckRow deposited(LocalDate on) {
            depositOn = on;
            status = "DEPOSITED";
            return this;
        }

        CheckRow cleared() {
            status = "CLEARED";
            return this;
        }

        CheckRow rejected(String reason) {
            rejection = reason;
            status = "REJECTED";
            return this;
        }

        CheckRow cancelled() {
            cancellation = "Error de carga";
            status = "CANCELLED";
            return this;
        }

        long save() {
            Long paymentId = null;
            Long receivedTx = null;
            if (direction.equals("RECEIVED") && incomeOn == null) {
                paymentId = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                        + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, ?, ?) "
                        + "RETURNING id", Long.class, String.format("S-%06d", nextReceipt++), peralta, cheque, wallet,
                        Date.valueOf(today.minusDays(10)), amount, staffUser);
            }
            if (incomeOn != null) {
                receivedTx = transaction("INCOME", incomeAccount, wallet, incomeOn, incomeParty, incomePartyName,
                        String.format("I-%06d", nextReceipt++));
            }
            Long spentTx = null;
            if (expenseOn != null) {
                spentTx = transaction("EXPENSE", expenseAccount, direction.equals("ISSUED") ? bank : wallet, expenseOn,
                        expenseParty, null, null);
                } else if (direction.equals("ISSUED")) {
                spentTx = transaction("EXPENSE", expenseAccount, bank, today.minusDays(2),
                        thirdParty("Proveedor genérico " + number), null, null);
                }
            Long deposit = depositOn == null ? null
                    : jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                            + "transfer_date, amount, description, created_by_user_id) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                            Long.class, wallet, bank, Date.valueOf(depositOn), amount, "Depósito cheque " + number,
                            staffUser);
            return jdbc.queryForObject("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, "
                    + "due_date, is_electronic, issuer_name, issuer_tax_id, payment_id, received_cash_transaction_id, "
                    + "spent_cash_transaction_id, deposit_transfer_id, status, rejection_reason, cancelled_reason, "
                    + "created_by_user_id) VALUES (?::check_direction, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                    + "?::check_status, ?, ?, ?) RETURNING id", Long.class, direction, number, bankName, amount,
                    Date.valueOf(issue), Date.valueOf(due), electronic, issuerName, issuerTaxId, paymentId, receivedTx,
                    spentTx, deposit, status, rejection, cancellation, staffUser);
        }

        private long transaction(String dir, long resultAccount, long financial, LocalDate on, Long party,
                                 String partyName, String receipt) {
            return jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                    + "payment_method_id, transaction_date, description, total_amount, third_party_id, third_party_name, "
                    + "receipt_number, created_by_user_id) VALUES (?::transaction_direction, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "RETURNING id", Long.class, dir, resultAccount, financial, cheque, Date.valueOf(on),
                    "Movimiento del cheque " + number, amount, party, partyName, receipt, staffUser);
        }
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
