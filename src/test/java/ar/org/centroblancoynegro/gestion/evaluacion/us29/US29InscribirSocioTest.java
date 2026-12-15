package ar.org.centroblancoynegro.gestion.evaluacion.us29;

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
 * Tests ocultos de la US-29 · Inscribir un socio a un grupo.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * operación miran la base para confirmar qué quedó guardado.
 * La fecha por defecto, los selectores y los datos precargados son de la
 * pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-29 · Inscribir un socio a un grupo")
class US29InscribirSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/enrollments";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    /** Categoría de los socios de prueba, salvo que el test diga otra. */
    long activoMayor;

    long natacion;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, precios, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, member_categories, disciplines, billable_concepts "
                + "RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        activoMayor = createCategory("Activo mayor");
        natacion = createDiscipline("Natación", true);
        nextMemberNumber = 2900;
    }

    // ------------------------------------------------------------------
    //  La inscripción
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Inscripción válida: con fecha de hoy queda inscripto, activo y sin tarifa fija")
    void inscripcionValida() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> response = staff.post(URL, request(member, group, today, null));

        assertThat(response.statusCode()).isEqualTo(201);
        String body = response.body();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(URL + "/" + id));
        assertThat((String) JsonPath.read(body, "$.enrolledOn")).isEqualTo(today.toString());
        assertThat((Object) JsonPath.read(body, "$.endedOn")).isNull();
        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isTrue();
        assertThat(((Number) JsonPath.read(body, "$.member.id")).longValue()).isEqualTo(member);
        assertThat(((Number) JsonPath.read(body, "$.member.memberNumber")).intValue()).isEqualTo(2900);
        assertThat((String) JsonPath.read(body, "$.member.lastName")).isEqualTo("Peralta");
        assertThat(((Number) JsonPath.read(body, "$.group.id")).longValue()).isEqualTo(group);
        assertThat(((Number) JsonPath.read(body, "$.group.discipline.id")).longValue()).isEqualTo(natacion);
        assertThat((Object) JsonPath.read(body, "$.concept")).isNull();

        Map<String, Object> row = enrollmentRow(id);
        assertThat(((Number) row.get("member_id")).longValue()).isEqualTo(member);
        assertThat(((Number) row.get("discipline_group_id")).longValue()).isEqualTo(group);
        assertThat(row.get("enrolled_on").toString()).isEqualTo(today.toString());
        assertThat(row.get("ended_on")).isNull();
        assertThat(row.get("concept_id")).isNull();
    }

    @Test
    @DisplayName("Fecha futura: con fecha de mañana se rechaza con FUTURE_ENROLLMENT_DATE y no se guarda nada")
    void fechaFutura() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        Errors.verify(staff.post(URL, request(member, group, today.plusDays(1), null)), 400, "FUTURE_ENROLLMENT_DATE");

        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Se superpone con una inscripción cerrada: una fecha anterior o igual a la baja se rechaza; el día siguiente se acepta")
    void seSuperponeConUnaInscripcionCerrada() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        enroll(member, group, LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30), null);

        for (LocalDate date : List.of(LocalDate.of(2025, 6, 1), LocalDate.of(2025, 11, 30), LocalDate.of(2024, 1, 10))) {
            HttpResponse<String> response = staff.post(URL, request(member, group, date, null));
            Errors.verify(response, 409, "ENROLLMENT_OVERLAP");
            assertThat((String) JsonPath.read(response.body(), "$.details.enrolledOn")).as(date.toString())
                    .isEqualTo("2025-03-01");
            assertThat((String) JsonPath.read(response.body(), "$.details.endedOn")).isEqualTo("2025-11-30");
        }
        assertThat(enrollmentCount()).isEqualTo(1);

        assertThat(staff.post(URL, request(member, group, LocalDate.of(2025, 12, 1), null)).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Antes de su ingreso al club: un día antes del ingreso se rechaza con su fecha de ingreso; el mismo día se acepta")
    void antesDeSuIngresoAlClub() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2026, 3, 1));

        HttpResponse<String> before = staff.post(URL, request(member, group, LocalDate.of(2026, 2, 28), null));

        Errors.verify(before, 409, "BEFORE_MEMBER_JOINED");
        assertThat((String) JsonPath.read(before.body(), "$.details.joinedOn")).isEqualTo("2026-03-01");
        assertThat(enrollmentCount()).isZero();
        assertThat(staff.post(URL, request(member, group, LocalDate.of(2026, 3, 1), null)).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Doble inscripción activa: ya inscripto y activo se rechaza con ALREADY_ENROLLED y desde cuándo está anotado")
    void dobleInscripcionActiva() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        enroll(member, group, LocalDate.of(2026, 3, 14), null, null);

        HttpResponse<String> response = staff.post(URL, request(member, group, today, null));

        Errors.verify(response, 409, "ALREADY_ENROLLED");
        assertThat((String) JsonPath.read(response.body(), "$.details.enrolledOn")).isEqualTo("2026-03-14");
        assertThat((Object) JsonPath.read(response.body(), "$.details.endedOn")).isNull();
        assertThat(enrollmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Doble inscripción activa con baja programada: sigue vigente, así que también se rechaza")
    void dobleInscripcionConBajaProgramada() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        enroll(member, group, LocalDate.of(2026, 3, 14), today.plusDays(20), null);

        HttpResponse<String> response = staff.post(URL, request(member, group, today, null));

        Errors.verify(response, 409, "ALREADY_ENROLLED");
        assertThat((String) JsonPath.read(response.body(), "$.details.enrolledOn")).isEqualTo("2026-03-14");
        assertThat((String) JsonPath.read(response.body(), "$.details.endedOn")).isEqualTo(today.plusDays(20).toString());
        assertThat(enrollmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Volver a inscribirse después de una baja: queda una inscripción nueva y la anterior no cambia")
    void volverAInscribirseDespuesDeUnaBaja() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        long old = enroll(member, group, LocalDate.of(2025, 2, 5), LocalDate.of(2025, 11, 30), null);

        HttpResponse<String> response = staff.post(URL, request(member, group, today, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(id).isNotEqualTo(old);
        assertThat(enrollmentCount()).isEqualTo(2);
        Map<String, Object> previous = enrollmentRow(old);
        assertThat(previous.get("enrolled_on").toString()).isEqualTo("2025-02-05");
        assertThat(previous.get("ended_on").toString()).isEqualTo("2025-11-30");
        assertThat(enrollmentRow(id).get("ended_on")).isNull();
    }

    @Test
    @DisplayName("Varios grupos a la vez: inscripto en un grupo, se lo puede inscribir en otro")
    void variosGruposALaVez() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long other = createGroup(createDiscipline("Vóley", true), "Sub-14", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        enroll(member, group, LocalDate.of(2026, 3, 14), null, null);

        assertThat(staff.post(URL, request(member, other, today, null)).statusCode()).isEqualTo(201);
        assertThat(enrollmentCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Socio inactivo: un socio dado de baja se rechaza con MEMBER_INACTIVE y no se guarda nada")
    void socioInactivo() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = DATE '2026-06-30' WHERE id = ?", member);

        Errors.verify(staff.post(URL, request(member, group, today, null)), 409, "MEMBER_INACTIVE");

        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Cupo completo: con el grupo lleno, la inscripción se acepta igual y queda guardada")
    void cupoCompleto() {
        long full = createGroup(natacion, "Pre-competitivo", 2, true);
        enroll(createMember("Mario", "Acosta", null, LocalDate.of(2020, 1, 1)), full, LocalDate.of(2026, 3, 2), null, null);
        enroll(createMember("Diego", "Avalos", null, LocalDate.of(2020, 1, 1)), full, LocalDate.of(2026, 3, 4), null, null);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> response = staff.post(URL, request(member, full, today, null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(enrollmentCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("Edad fuera del rango: un socio más chico o más grande que el rango del grupo se inscribe igual")
    void edadFueraDelRango() {
        long group = jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, min_age, max_age, is_active) "
                        + "VALUES (?, 'Pre-competitivo', 9, 13, true) RETURNING id", Long.class, natacion);
        long tooYoung = createMember("Tomás", "Domínguez", today.minusYears(8), LocalDate.of(2020, 1, 1));
        long tooOld = createMember("Malena", "Villalba", today.minusYears(16), LocalDate.of(2020, 1, 1));

        assertThat(staff.post(URL, request(tooYoung, group, today, null)).statusCode()).isEqualTo(201);
        assertThat(staff.post(URL, request(tooOld, group, today, null)).statusCode()).isEqualTo(201);
        assertThat(enrollmentCount()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Tarifa fija
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Tarifa por defecto: sin elegir tarifa, la inscripción queda sin tarifa fija")
    void tarifaPorDefecto() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long general = concept(group, null, null, true, true);
        price(general, "18000.00", today.minusMonths(1));
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> response = staff.post(URL, request(member, group, today, null));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((Object) JsonPath.read(response.body(), "$.concept")).isNull();
        assertThat(enrollmentRow(((Number) JsonPath.read(response.body(), "$.id")).longValue()).get("concept_id")).isNull();
    }

    @Test
    @DisplayName("Tarifa fija: elegida una tarifa del grupo, aunque no sea la de su categoría, queda guardada en la inscripción")
    void tarifaFija() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long socioPleno = createCategory("Socio pleno");
        long general = concept(group, null, null, true, true);
        long pleno = concept(group, socioPleno, "Socio pleno", false, true);
        price(general, "18000.00", today.minusMonths(1));
        price(pleno, "9000.00", today.minusMonths(1));
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> response = staff.post(URL, request(member, group, today, pleno));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(((Number) JsonPath.read(response.body(), "$.concept.id")).longValue()).isEqualTo(pleno);
        assertThat((String) JsonPath.read(response.body(), "$.concept.name")).isEqualTo("Socio pleno");
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) enrollmentRow(id).get("concept_id")).longValue()).isEqualTo(pleno);
    }

    @Test
    @DisplayName("Qué tarifas se ofrecen: un concepto de otro grupo o inexistente responde VALIDATION_ERROR en conceptId")
    void tarifaDeOtroGrupo() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long other = createGroup(natacion, "Escuelita", 10, true);
        long foreign = concept(other, null, null, true, true);
        price(foreign, "12000.00", today.minusMonths(1));
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        for (long conceptId : new long[] {foreign, 99999}) {
            HttpResponse<String> response = staff.post(URL, request(member, group, today, conceptId));
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("conceptId");
        }
        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Cuál es la que corresponde: con memberId, isApplicable marca la tarifa de su categoría o, si no hay, la por defecto")
    void cualEsLaQueCorresponde() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long cadete = createCategory("Cadete");
        long general = concept(group, null, null, true, true);
        long rateCadete = concept(group, cadete, "Cadete", false, true);
        long medioMes = concept(group, null, "Medio mes", false, true);
        long inactive = concept(group, null, "Pileta libre", false, false); // inactivo: lo filtra la pantalla
        price(general, "18000.00", today.minusMonths(1));
        price(rateCadete, "12000.00", today.minusMonths(1));
        long cadeteMember = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        jdbc.update("UPDATE members SET member_category_id = ? WHERE id = ?", cadete, cadeteMember);
        long adult = createMember("Luis", "Medina", LocalDate.of(1990, 1, 1), LocalDate.of(2020, 1, 1));

        List<Map<String, Object>> forCadete = rates(group, cadeteMember);
        List<Map<String, Object>> forAdult = rates(group, adult);

        assertThat(forCadete).filteredOn(c -> Boolean.TRUE.equals(c.get("isActive")))
                .extracting(c -> ((Number) c.get("id")).longValue())
                .containsExactlyInAnyOrder(general, rateCadete, medioMes);
        assertThat(forCadete).filteredOn(c -> ((Number) c.get("id")).longValue() == inactive)
                .allSatisfy(c -> assertThat(c.get("isApplicable")).isNotEqualTo(true));
        assertThat(applicable(forCadete)).containsExactly(rateCadete);
        assertThat(new BigDecimal(byId(forCadete, rateCadete).get("currentPrice").toString()))
                .isEqualByComparingTo("12000.00");
        assertThat(applicable(forAdult)).containsExactly(general);
    }

    @Test
    @DisplayName("Concepto inactivo: si la tarifa elegida está desactivada se rechaza con CONCEPT_INACTIVE")
    void conceptoInactivo() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long medioMes = concept(group, null, "Medio mes", false, false);
        price(medioMes, "9500.00", today.minusMonths(1));
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        Errors.verify(staff.post(URL, request(member, group, today, medioMes)), 409, "CONCEPT_INACTIVE");

        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Tarifa sin precio: elegida sin precio, la que le corresponde con precio futuro o sin ninguna tarifa, se inscribe igual")
    void tarifaSinPrecio() {
        long cadete = createCategory("Cadete");
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        jdbc.update("UPDATE members SET member_category_id = ? WHERE id = ?", cadete, member);

        // Elige una tarifa sin precio.
        long a = createGroup(natacion, "Grupo A", 10, true);
        long matricula = concept(a, null, "Matrícula", false, true);
        price(concept(a, null, null, true, true), "18000.00", today.minusMonths(1));
        // Sin elegir: la de su categoría solo tiene un precio futuro.
        long b = createGroup(natacion, "Grupo B", 10, true);
        price(concept(b, cadete, "Cadete", false, true), "12000.00", today.plusDays(1));
        // Sin elegir y el grupo no tiene ninguna tarifa.
        long c = createGroup(natacion, "Grupo C", 10, true);

        HttpResponse<String> chosen = staff.post(URL, request(member, a, today, matricula));
        HttpResponse<String> futurePrice = staff.post(URL, request(member, b, today, null));
        HttpResponse<String> none = staff.post(URL, request(member, c, today, null));

        assertThat(chosen.statusCode()).isEqualTo(201);
        assertThat(((Number) JsonPath.read(chosen.body(), "$.concept.id")).longValue()).isEqualTo(matricula);
        assertThat(futurePrice.statusCode()).isEqualTo(201);
        assertThat(none.statusCode()).isEqualTo(201);
        assertThat(enrollmentCount()).isEqualTo(3);
    }

    // ------------------------------------------------------------------
    //  Validaciones al confirmar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("El grupo se valida igual al confirmar: grupo inactivo o de disciplina desactivada responden GROUP_INACTIVE con su motivo")
    void elGrupoSeValidaAlConfirmar() {
        long inactive = createGroup(natacion, "Pre-competitivo", 10, false);
        long ofInactiveDiscipline = createGroup(createDiscipline("Tenis", false), "Iniciación", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> group = staff.post(URL, request(member, inactive, today, null));
        HttpResponse<String> discipline = staff.post(URL, request(member, ofInactiveDiscipline, today, null));

        Errors.verify(group, 409, "GROUP_INACTIVE");
        assertThat((String) JsonPath.read(group.body(), "$.details.reason")).isEqualTo("GROUP");
        Errors.verify(discipline, 409, "GROUP_INACTIVE");
        assertThat((String) JsonPath.read(discipline.body(), "$.details.reason")).isEqualTo("DISCIPLINE");
        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Orden de los controles: con varios problemas a la vez se responde el primero del contrato")
    void ordenDeLosControles() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long inactiveGroup = createGroup(natacion, "Escuelita", 10, false);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2026, 3, 1));
        enroll(member, group, LocalDate.of(2026, 3, 14), null, null);
        long inactiveMember = createMember("Rosa", "Quiroga", null, LocalDate.of(2020, 1, 1));
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = DATE '2026-06-30' WHERE id = ?", inactiveMember);

        // Socio inactivo antes que grupo inactivo.
        Errors.verify(staff.post(URL, request(inactiveMember, inactiveGroup, today, null)), 409, "MEMBER_INACTIVE");
        // Fecha futura antes que ya inscripto.
        Errors.verify(staff.post(URL, request(member, group, today.plusDays(1), null)), 400, "FUTURE_ENROLLMENT_DATE");
        // Antes del ingreso antes que ya inscripto.
        Errors.verify(staff.post(URL, request(member, group, LocalDate.of(2026, 1, 10), null)), 409,
                "BEFORE_MEMBER_JOINED");
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede inscribir, el administrador sí")
    void soloSecretariaYAdministrador() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").post(URL, request(member, group, today, null)), 403, "FORBIDDEN");
        assertThat(enrollmentCount()).isZero();
        assertThat(loggedIn("admin@gmail.com").post(URL, request(member, group, today, null)).statusCode()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos inválidos: sin socio, sin grupo o con una fecha mal escrita responde VALIDATION_ERROR")
    void datosInvalidos() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        HttpResponse<String> noMember = staff.post(URL,
                "{\"disciplineGroupId\": " + group + ", \"enrolledOn\": \"" + today + "\", \"conceptId\": null}");
        HttpResponse<String> noGroup = staff.post(URL,
                "{\"memberId\": " + member + ", \"enrolledOn\": \"" + today + "\", \"conceptId\": null}");
        HttpResponse<String> badDate = staff.post(URL,
                "{\"memberId\": " + member + ", \"disciplineGroupId\": " + group
                        + ", \"enrolledOn\": \"31/02/2026\", \"conceptId\": null}");

        Errors.verify(noMember, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(noMember.body(), "$.details.fields")).contains("memberId");
        Errors.verify(noGroup, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(noGroup.body(), "$.details.fields")).contains("disciplineGroupId");
        Errors.verify(badDate, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(badDate.body(), "$.details.fields")).contains("enrolledOn");
        assertThat(enrollmentCount()).isZero();
    }

    @Test
    @DisplayName("Socio o grupo inexistente: responden MEMBER_NOT_FOUND y GROUP_NOT_FOUND")
    void socioOGrupoInexistente() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        Errors.verify(staff.post(URL, request(9999, group, today, null)), 404, "MEMBER_NOT_FOUND");
        Errors.verify(staff.post(URL, request(member, 9999, today, null)), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no se guarda nada")
    void sinSesion() {
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long member = createMember("Juana", "Peralta", LocalDate.of(2014, 3, 14), LocalDate.of(2020, 1, 1));

        Errors.verify(new Client(port).post(URL, request(member, group, today, null)), 401, "UNAUTHENTICATED");
        assertThat(enrollmentCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String request(long memberId, long groupId, LocalDate enrolledOn, Long conceptId) {
        return "{\"memberId\": " + memberId + ", \"disciplineGroupId\": " + groupId
                + ", \"enrolledOn\": \"" + enrolledOn + "\", \"conceptId\": " + conceptId + "}";
    }

    private List<Map<String, Object>> rates(long groupId, long memberId) {
        HttpResponse<String> response = staff.get(
                "/api/billable-concepts?type=ACTIVITY&disciplineGroupId=" + groupId + "&memberId=" + memberId);
        assertThat(response.statusCode()).isEqualTo(200);
        return JsonPath.read(response.body(), "$");
    }

    private static List<Long> applicable(List<Map<String, Object>> concepts) {
        return concepts.stream().filter(c -> Boolean.TRUE.equals(c.get("isApplicable")))
                .map(c -> ((Number) c.get("id")).longValue()).toList();
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el elemento %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private int enrollmentCount() {
        return jdbc.queryForObject("SELECT count(*) FROM enrollments", Integer.class);
    }

    private Map<String, Object> enrollmentRow(long id) {
        return jdbc.queryForMap("SELECT * FROM enrollments WHERE id = ?", id);
    }

    private long createCategory(String name) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES (?, true) RETURNING id",
                Long.class, name);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', ?) "
                        + "RETURNING id", Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, Integer capacity, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, capacity, active);
    }

    private long createMember(String firstName, String lastName, LocalDate birthDate, LocalDate joinedOn) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, birthDate == null ? null : Date.valueOf(birthDate));
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', ?) RETURNING id",
                Long.class, person, nextMemberNumber++, activoMayor, Date.valueOf(joinedOn));
    }

    private long enroll(long memberId, long groupId, LocalDate enrolledOn, LocalDate endedOn, Long conceptId) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on, concept_id) "
                        + "VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn),
                endedOn == null ? null : Date.valueOf(endedOn), conceptId);
    }

    private long concept(long groupId, Long categoryId, String name, boolean isDefault, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, discipline_group_id, member_category_id, name, is_default, "
                        + "is_active) VALUES ('ACTIVITY', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, groupId, categoryId, name, isDefault, active);
    }

    private void price(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                conceptId, new BigDecimal(amount), Date.valueOf(validFrom));
    }
}
