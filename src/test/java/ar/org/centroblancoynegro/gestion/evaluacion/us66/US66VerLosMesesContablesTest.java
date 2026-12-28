package ar.org.centroblancoynegro.gestion.evaluacion.us66;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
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
 * Tests ocultos de la US-66 · Ver los meses contables y su estado.
 *
 * Son de caja negra: los meses cerrados se cargan con SQL directo en
 * accounting_periods y la pantalla se pide por HTTP. Como dependen de la fecha
 * de hoy, los casos se arman relativos al mes en curso.
 *
 * Cómo se ve el mes en curso, los botones de cerrar y reabrir y el selector de
 * año van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-66 · Ver los meses contables y su estado")
class US66VerLosMesesContablesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/accounting-periods";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada. */
    Client accountant;

    long accountantUser;

    YearMonth thisMonth;

    @BeforeEach
    void setUpDatabase() {
        jdbc.execute("TRUNCATE accounting_periods, user_roles, users, people RESTART IDENTITY CASCADE");
        thisMonth = YearMonth.from(LocalDate.now(CLUB_ZONE));
        data = new TestData(jdbc);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        accountantUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'contador@gmail.com'", Long.class);
        jdbc.update("UPDATE people SET first_name = 'Carlos', last_name = 'Ibáñez' "
                + "WHERE id = (SELECT person_id FROM users WHERE id = ?)", accountantUser);
        accountant = loggedIn("contador@gmail.com");
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado del año: sin elegir año trae los doce meses del año en curso, de enero a diciembre, cada uno con su estado")
    void listadoDelAnio() {
        String body = periods(null);

        assertThat(((Number) JsonPath.read(body, "$.year")).intValue()).isEqualTo(thisMonth.getYear());
        List<Number> months = JsonPath.read(body, "$.months[*].month");
        assertThat(months.stream().map(Number::intValue).toList())
                .containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        List<String> statuses = JsonPath.read(body, "$.months[*].status");
        assertThat(statuses).hasSize(12).allMatch(status -> status.equals("OPEN") || status.equals("CLOSED"));
    }

    @Test
    @DisplayName("Cambiar de año: muestra los doce meses del año elegido, desde el más viejo con un mes cerrado hasta el año en curso")
    void cambiarDeAnio() {
        int oldest = thisMonth.getYear() - 2;
        close(YearMonth.of(oldest, 6), null);

        String body = periods(oldest);

        assertThat(((Number) JsonPath.read(body, "$.year")).intValue()).isEqualTo(oldest);
        assertThat(((Number) JsonPath.read(body, "$.firstYear")).intValue()).isEqualTo(oldest);
        assertThat(JsonPath.<List<Object>>read(body, "$.months")).hasSize(12);
        assertThat(status(body, 6)).isEqualTo("CLOSED");
        assertThat(((Number) JsonPath.read(periods(oldest + 1), "$.year")).intValue()).isEqualTo(oldest + 1);

        assertThat(invalidYear(oldest - 1)).contains("year");
        assertThat(invalidYear(thisMonth.getYear() + 1)).contains("year");
    }

    @Test
    @DisplayName("Cambiar de año sin meses cerrados: el primer año es el en curso y no se puede ir a uno anterior")
    void cambiarDeAnioSinMesesCerrados() {
        String body = periods(null);

        assertThat(((Number) JsonPath.read(body, "$.firstYear")).intValue()).isEqualTo(thisMonth.getYear());
        assertThat(invalidYear(thisMonth.getYear() - 1)).contains("year");
    }

    @Test
    @DisplayName("Meses sin cerrar nunca: un mes sin fila o reabierto figura abierto y sin datos de cierre")
    void mesesSinCerrarNunca() {
        int year = thisMonth.getYear() - 1;
        close(YearMonth.of(year, 2), null);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed) VALUES (?, 3, false)", year);

        String body = periods(year);

        assertThat(status(body, 2)).isEqualTo("CLOSED");
        for (int month : List.of(1, 3, 4, 12)) {
            assertThat(status(body, month)).as("mes %d", month).isEqualTo("OPEN");
            assertThat((Object) JsonPath.read(month(body, month), "$.closedAt")).as("mes %d", month).isNull();
            assertThat((Object) JsonPath.read(month(body, month), "$.closedBy")).as("mes %d", month).isNull();
        }
    }

    @Test
    @DisplayName("Mes en curso a la vista: solo el mes actual del año en curso está señalado")
    void mesEnCursoALaVista() {
        close(YearMonth.of(thisMonth.getYear() - 1, 5), null);

        String body = periods(null);

        for (int month = 1; month <= 12; month++) {
            assertThat(current(body, month)).as("mes %d", month).isEqualTo(month == thisMonth.getMonthValue());
        }
        String lastYear = periods(thisMonth.getYear() - 1);
        for (int month = 1; month <= 12; month++) {
            assertThat(current(lastYear, month)).as("mes %d del año anterior", month).isFalse();
        }
    }

    // ------------------------------------------------------------------
    //  Acceso a cerrar y reabrir
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acceso a cerrar: solo el mes siguiente al último cerrado, si ya terminó")
    void accesoACerrar() {
        int year = thisMonth.getYear() - 1;
        close(YearMonth.of(year, 1), null);
        close(YearMonth.of(year, 2), null);
        close(YearMonth.of(year, 3), null);

        String body = periods(year);

        for (int month = 1; month <= 12; month++) {
            assertThat(canClose(body, month)).as("mes %d", month).isEqualTo(month == 4);
        }
        String thisYear = periods(null);
        for (int month = 1; month <= 12; month++) {
            assertThat(canClose(thisYear, month)).as("mes %d del año en curso", month).isFalse();
        }
    }

    @Test
    @DisplayName("Acceso a cerrar con el mes en curso como siguiente: no se ofrece cerrar ningún mes porque no terminó")
    void accesoACerrarMesNoTerminado() {
        YearMonth previous = thisMonth.minusMonths(1);
        close(previous, null);

        for (int year : List.of(previous.getYear(), thisMonth.getYear())) {
            String body = periods(year);
            for (int month = 1; month <= 12; month++) {
                assertThat(canClose(body, month)).as("%d-%d", year, month).isFalse();
            }
        }
    }

    @Test
    @DisplayName("Acceso a cerrar sin meses cerrados: se ofrece cerrar cualquier mes que ya terminó, y no el en curso ni los futuros")
    void accesoACerrarSinMesesCerrados() {
        String body = periods(null);

        for (int month = 1; month <= 12; month++) {
            assertThat(canClose(body, month)).as("mes %d", month).isEqualTo(month < thisMonth.getMonthValue());
        }
    }

    @Test
    @DisplayName("Acceso a reabrir: solo el último mes cerrado; ni los cerrados anteriores ni los abiertos")
    void accesoAReabrir() {
        int year = thisMonth.getYear() - 1;
        close(YearMonth.of(year, 1), null);
        close(YearMonth.of(year, 2), null);
        close(YearMonth.of(year, 3), null);

        String body = periods(year);

        for (int month = 1; month <= 12; month++) {
            assertThat(canReopen(body, month)).as("mes %d", month).isEqualTo(month == 3);
        }
        String thisYear = periods(null);
        for (int month = 1; month <= 12; month++) {
            assertThat(canReopen(thisYear, month)).as("mes %d del año en curso", month).isFalse();
        }
    }

    // ------------------------------------------------------------------
    //  Quién y cuándo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Quién y cuándo: un mes cerrado trae quién lo cerró y en qué momento")
    void quienYCuando() {
        int year = thisMonth.getYear() - 1;
        Instant closedAt = OffsetDateTime.parse(year + "-02-05T10:30:00-03:00").toInstant();
        close(YearMonth.of(year, 1), closedAt);

        String month = month(periods(year), 1);

        assertThat(((Number) JsonPath.read(month, "$.closedBy.id")).longValue()).isEqualTo(accountantUser);
        assertThat((String) JsonPath.read(month, "$.closedBy.name")).contains("Ibáñez");
        assertThat(instant(JsonPath.read(month, "$.closedAt"))).isEqualTo(closedAt);
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: contador, administrador y secretaría ven los meses; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        for (String role : List.of("ADMIN", "STAFF")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            assertThat(loggedIn(email).get(URL).statusCode()).as(role).isEqualTo(200);
        }
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(loggedIn(email).get(URL), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Cierra el mes como lo haría el contador; sin momento, a las 10 del día 5 del mes siguiente. */
    private void close(YearMonth month, Instant at) {
        Instant when = at != null ? at
                : month.plusMonths(1).atDay(5).atTime(10, 0).atZone(CLUB_ZONE).toInstant();
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at, closed_by_user_id) "
                + "VALUES (?, ?, true, ?, ?)", month.getYear(), month.getMonthValue(), Timestamp.from(when),
                accountantUser);
    }

    private String periods(Integer year) {
        HttpResponse<String> response = accountant.get(URL + (year == null ? "" : "?year=" + year));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private List<String> invalidYear(int year) {
        HttpResponse<String> response = accountant.get(URL + "?year=" + year);
        Errors.verify(response, 400, "VALIDATION_ERROR");
        return JsonPath.read(response.body(), "$.details.fields");
    }

    /** El mes pedido, como JSON. */
    private static String month(String body, int month) {
        List<Map<String, Object>> found = JsonPath.read(body, "$.months[?(@.month == " + month + ")]");
        assertThat(found).as("el mes %d", month).hasSize(1);
        return JsonPath.parse(found.get(0)).jsonString();
    }

    private static String status(String body, int month) {
        return JsonPath.read(month(body, month), "$.status");
    }

    private static boolean current(String body, int month) {
        return JsonPath.read(month(body, month), "$.current");
    }

    private static boolean canClose(String body, int month) {
        return JsonPath.read(month(body, month), "$.canClose");
    }

    private static boolean canReopen(String body, int month) {
        return JsonPath.read(month(body, month), "$.canReopen");
    }

    /** Acepta el momento con zona o sin ella; sin zona, se toma como hora del club. */
    private static Instant instant(String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException withoutZone) {
            return LocalDateTime.parse(value).atZone(CLUB_ZONE).toInstant();
        }
    }
}
