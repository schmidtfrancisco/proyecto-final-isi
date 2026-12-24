package ar.org.centroblancoynegro.gestion.evaluacion.us33;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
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
 * Tests ocultos de la US-33 · Cerrar inscripciones en bloque.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada cierre
 * miran la base para confirmar qué quedó guardado.
 *
 * Datos base: Natación · Pre-competitivo con cuatro inscripciones activas
 * (Peralta, Domínguez, Sosa y Villalba, inscriptos en marzo de 2026).
 *
 * Que vengan todas elegidas, la vista previa, la confirmación aparte y que la
 * acción no se ofrezca sin inscripciones activas son de la pantalla y van en
 * la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-33 · Cerrar inscripciones en bloque")
class US33CerrarInscripcionesEnBloqueTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final LocalDate MARCH_14 = LocalDate.of(2026, 3, 14);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long category;

    long natacion;

    /** Natación · Pre-competitivo. */
    long group;

    long peralta;

    long dominguez;

    long sosa;

    long villalba;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo mayor', true) RETURNING id", Long.class);
        natacion = createDiscipline("Natación");
        group = createGroup(natacion, "Pre-competitivo");
        nextMemberNumber = 3000;
        peralta = enroll(createMember("Juana", "Peralta"), group, MARCH_14, null);
        dominguez = enroll(createMember("Tomás", "Domínguez"), group, MARCH_14, null);
        sosa = enroll(createMember("Rodrigo", "Sosa"), group, MARCH_14, null);
        villalba = enroll(createMember("Malena", "Villalba"), group, MARCH_14, null);
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE enrollments DROP CONSTRAINT IF EXISTS us33_block");
    }

    // ------------------------------------------------------------------
    //  El cierre
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cierre de un grupo entero: las cuatro quedan cerradas con la fecha indicada y salen del listado de activas")
    void cierreDeUnGrupoEntero() {
        HttpResponse<String> response = staff.post(url(group), request(today, peralta, dominguez, sosa, villalba));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String body = response.body();
        assertThat((String) JsonPath.read(body, "$.endedOn")).isEqualTo(today.toString());
        assertThat(((Number) JsonPath.read(body, "$.count")).intValue()).isEqualTo(4);
        assertThat(ids(body, "$.enrollments[*].id")).containsExactlyInAnyOrder(peralta, dominguez, sosa, villalba);
        assertThat(JsonPath.<List<Boolean>>read(body, "$.enrollments[*].isActive")).containsOnly(false);
        for (long enrollment : List.of(peralta, dominguez, sosa, villalba)) {
            assertThat(endedOn(enrollment)).isEqualTo(today.toString());
        }
        assertThat(activeIds(group)).isEmpty();
    }

    @Test
    @DisplayName("Selección parcial: se cierran solo las elegidas y el resto sigue activo")
    void seleccionParcial() {
        LocalDate endedOn = LocalDate.of(2026, 6, 30);

        HttpResponse<String> response = staff.post(url(group), request(endedOn, peralta, sosa));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.count")).intValue()).isEqualTo(2);
        assertThat(endedOn(peralta)).isEqualTo("2026-06-30");
        assertThat(endedOn(sosa)).isEqualTo("2026-06-30");
        assertThat(endedOn(dominguez)).isNull();
        assertThat(endedOn(villalba)).isNull();
        assertThat(activeIds(group)).containsExactlyInAnyOrder(dominguez, villalba);
    }

    @Test
    @DisplayName("Bajas ya programadas: figuran entre las activas con su fecha, y al cerrarlas en bloque quedan con la fecha nueva")
    void bajasYaProgramadas() {
        LocalDate scheduled = today.plusDays(20);
        jdbc.update("UPDATE enrollments SET ended_on = ? WHERE id = ?", Date.valueOf(scheduled), peralta);

        HttpResponse<String> list = staff.get("/api/discipline-groups/" + group + "/enrollments");
        List<String> scheduledDates = JsonPath.read(list.body(), "$[?(@.id == " + peralta + ")].endedOn");
        HttpResponse<String> response = staff.post(url(group), request(today, peralta, dominguez));

        assertThat(scheduledDates).containsExactly(scheduled.toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(endedOn(peralta)).isEqualTo(today.toString());
        assertThat(endedOn(dominguez)).isEqualTo(today.toString());
    }

    @Test
    @DisplayName("Atomicidad: si falla una de las elegidas no se cierra ninguna")
    void atomicidad() {
        jdbc.execute("ALTER TABLE enrollments ADD CONSTRAINT us33_block CHECK (id <> " + villalba
                + " OR ended_on IS NULL) NOT VALID");

        HttpResponse<String> response = staff.post(url(group), request(today, peralta, dominguez, sosa, villalba));

        assertThat(response.statusCode()).isNotEqualTo(200);
        for (long enrollment : List.of(peralta, dominguez, sosa, villalba)) {
            assertThat(endedOn(enrollment)).as("inscripción %d", enrollment).isNull();
        }
    }

    @Test
    @DisplayName("Cerrada mientras tanto: si una de las elegidas ya estaba cerrada responde ENROLLMENT_ALREADY_ENDED con cuáles, y no se cierra ninguna")
    void cerradaMientrasTanto() {
        LocalDate before = today.minusDays(2);
        jdbc.update("UPDATE enrollments SET ended_on = ? WHERE id IN (?, ?)", Date.valueOf(before), dominguez, sosa);

        HttpResponse<String> response = staff.post(url(group), request(today, peralta, dominguez, sosa, villalba));

        Errors.verify(response, 409, "ENROLLMENT_ALREADY_ENDED");
        assertThat(ids(response.body(), "$.details.enrollments[*].id")).containsExactlyInAnyOrder(dominguez, sosa);
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.enrollments[*].endedOn"))
                .containsOnly(before.toString());
        assertThat(endedOn(peralta)).isNull();
        assertThat(endedOn(villalba)).isNull();
        assertThat(endedOn(dominguez)).isEqualTo(before.toString());
    }

    @Test
    @DisplayName("Inscripto mientras tanto: una inscripción que no estaba entre las elegidas no se cierra")
    void inscriptoMientrasTanto() {
        List<Long> seen = List.of(peralta, dominguez, sosa, villalba);
        long newcomer = enroll(createMember("Lucía", "Acosta"), group, today, null);

        HttpResponse<String> response = staff.post(url(group), request(today, seen.toArray(Long[]::new)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(endedOn(newcomer)).isNull();
        assertThat(activeIds(group)).containsExactly(newcomer);
    }

    @Test
    @DisplayName("Fecha inválida para alguna: anterior a la inscripción de alguna responde END_BEFORE_ENROLLMENT con cuáles, y no se cierra ninguna")
    void fechaInvalidaParaAlguna() {
        long late = enroll(createMember("Lucía", "Acosta"), group, LocalDate.of(2026, 6, 8), null);

        HttpResponse<String> response = staff.post(url(group), request(LocalDate.of(2026, 5, 31), peralta, late));

        Errors.verify(response, 400, "END_BEFORE_ENROLLMENT");
        assertThat(ids(response.body(), "$.details.enrollments[*].id")).containsExactly(late);
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.enrollments[*].enrolledOn"))
                .containsExactly("2026-06-08");
        assertThat(endedOn(peralta)).isNull();
        assertThat(endedOn(late)).isNull();
    }

    @Test
    @DisplayName("Baja programada: con fecha futura quedan con esa fecha, siguen activas y en el listado de inscriptos")
    void bajaProgramada() {
        LocalDate future = today.plusDays(7);

        HttpResponse<String> response = staff.post(url(group), request(future, peralta, dominguez));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JsonPath.<List<Boolean>>read(response.body(), "$.enrollments[*].isActive")).containsOnly(true);
        assertThat(endedOn(peralta)).isEqualTo(future.toString());
        assertThat(endedOn(dominguez)).isEqualTo(future.toString());
        assertThat(activeIds(group)).contains(peralta, dominguez);
    }

    @Test
    @DisplayName("Las filas se conservan: ninguna inscripción se borra y todas conservan su fecha de inicio")
    void lasFilasSeConservan() {
        staff.post(url(group), request(today, peralta, dominguez, sosa, villalba));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM enrollments", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT DISTINCT enrolled_on FROM enrollments", Date.class))
                .containsExactly(Date.valueOf(MARCH_14));
    }

    @Test
    @DisplayName("Los cargos no se tocan: los cargos pendientes de esas inscripciones siguen pendientes y sin cambios")
    void losCargosNoSeTocan() {
        long charge = activityCharge(peralta);

        staff.post(url(group), request(today, peralta, dominguez));

        assertThat(jdbc.queryForMap("SELECT status::text AS status, amount, enrollment_id FROM charges WHERE id = ?", charge))
                .containsEntry("status", "PENDING")
                .containsEntry("enrollment_id", peralta)
                .hasEntrySatisfying("amount", amount -> assertThat(amount.toString()).isEqualTo("12000.00"));
    }

    @Test
    @DisplayName("Los socios no se tocan: siguen activos como socios")
    void losSociosNoSeTocan() {
        staff.post(url(group), request(today, peralta, dominguez, sosa, villalba));

        assertThat(jdbc.queryForList("SELECT DISTINCT status::text FROM members", String.class)).containsExactly("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM members WHERE left_on IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Secretaría y administrador: el administrador cierra; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").post(url(group), request(today, peralta));
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(loggedIn(email).post(url(group), request(today, dominguez)), 403, "FORBIDDEN");
        }

        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(endedOn(dominguez)).isNull();
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos inválidos: sin fecha, lista vacía, ids repetidos o de otro grupo responden VALIDATION_ERROR")
    void datosInvalidos() {
        long other = createGroup(natacion, "Escuelita");
        long outsider = enroll(createMember("Lucía", "Acosta"), other, MARCH_14, null);

        List<HttpResponse<String>> responses = List.of(
                staff.post(url(group), "{\"enrollmentIds\": [" + peralta + "]}"),
                staff.post(url(group), "{\"endedOn\": \"" + today + "\", \"enrollmentIds\": []}"),
                staff.post(url(group), request(today, peralta, peralta)),
                staff.post(url(group), request(today, peralta, outsider)),
                staff.post(url(group), request(today, peralta, 99999L)));

        for (HttpResponse<String> response : responses) {
            Errors.verify(response, 400, "VALIDATION_ERROR");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM enrollments WHERE ended_on IS NOT NULL", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("Grupo inexistente: responde GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(staff.post(url(99999), request(today, peralta)), 404, "GROUP_NOT_FOUND");
        assertThat(endedOn(peralta)).isNull();
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cierra nada")
    void sinSesion() {
        Errors.verify(new Client(port).post(url(group), request(today, peralta)), 401, "UNAUTHENTICATED");
        assertThat(endedOn(peralta)).isNull();
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long groupId) {
        return "/api/discipline-groups/" + groupId + "/enrollments/end";
    }

    private static String request(LocalDate endedOn, Long... enrollmentIds) {
        String ids = Arrays.stream(enrollmentIds).map(String::valueOf).collect(Collectors.joining(", "));
        return "{\"endedOn\": \"" + endedOn + "\", \"enrollmentIds\": [" + ids + "]}";
    }

    private static List<Long> ids(String body, String path) {
        List<Number> ids = JsonPath.read(body, path);
        return ids.stream().map(Number::longValue).toList();
    }

    /** Los ids del listado de inscriptos activos del grupo. */
    private List<Long> activeIds(long groupId) {
        HttpResponse<String> response = staff.get("/api/discipline-groups/" + groupId + "/enrollments");
        assertThat(response.statusCode()).isEqualTo(200);
        return ids(response.body(), "$[*].id");
    }

    private String endedOn(long enrollmentId) {
        Date date = jdbc.queryForObject("SELECT ended_on FROM enrollments WHERE id = ?", Date.class, enrollmentId);
        return date == null ? null : date.toString();
    }

    private long createDiscipline(String name) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', true) "
                        + "RETURNING id", Long.class, name);
    }

    private long createGroup(long disciplineId, String name) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, 20, true) "
                        + "RETURNING id", Long.class, disciplineId, name);
    }

    private long createMember(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private long enroll(long memberId, long groupId, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) VALUES (?, ?, ?, ?) "
                        + "RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn), endedOn == null ? null : Date.valueOf(endedOn));
    }

    /** Un cargo de actividad pendiente de esa inscripción, de abril de 2026. */
    private long activityCharge(long enrollmentId) {
        long memberId = jdbc.queryForObject("SELECT member_id FROM enrollments WHERE id = ?", Long.class, enrollmentId);
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('4.1.2.06.001', 'Natación', 'INCOME', true, true) RETURNING id", Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, group);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) "
                + "VALUES (2026, 4, DATE '2026-04-10') RETURNING id", Long.class);
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'ACTIVITY', ?, ?, 'Natación · Pre-competitivo - Abril 2026', 12000, ?, 'PENDING') "
                + "RETURNING id", Long.class, period, memberId, person, enrollmentId, concept, account);
    }
}
