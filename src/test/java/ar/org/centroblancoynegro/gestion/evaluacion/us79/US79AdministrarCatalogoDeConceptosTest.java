package ar.org.centroblancoynegro.gestion.evaluacion.us79;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-79 · Administrar el catálogo de conceptos.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Vista del nombre completo", "Solo cuentas
 * de ingreso imputables" y "Solo grupos, categorías y cuentas activos" (los
 * selectores) son de la pantalla y van en la lista de verificación del frontend.
 *
 * Datos de partida de cada test: la categoría Cadete con su concepto general
 * (por defecto) y la categoría Activo pleno; la disciplina Vóley con el grupo
 * Sub-14 y sus tres conceptos (general por defecto, «Socio pleno» con la
 * categoría Activo pleno y «Medio mes").
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-79 · Administrar el catálogo de conceptos")
class US79AdministrarCatalogoDeConceptosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");
    private static final String PATH = "/api/billable-concepts";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long otherAccount;      // 4.2.1.01.001 Alquiler de instalaciones
    long categoryAccount;   // 4.1.1.01.002 Cadete
    long groupAccount;      // 4.1.2.07.001 Vóley

    long cadete;
    long cadeteGeneral;
    long fullMember;

    long voley;
    long sub14;
    long sub14General;
    long sub14FullMember;
    long sub14HalfMonth;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (conceptos, precios, grupos, socios, cargos, configuración, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "disciplines, billing_periods RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Club de prueba') "
                + "ON CONFLICT (id) DO UPDATE SET enrollment_concept_id = NULL, special_price_default_category = NULL");
        today = LocalDate.now(CLUB_ZONE);
        nextMemberNumber = 7900;
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        otherAccount = createPlanAccount("4.2.1.01.001", "Alquiler de instalaciones", "INCOME", true, true);
        categoryAccount = createPlanAccount("4.1.1.01.002", "Cadete", "INCOME", true, true);
        groupAccount = createPlanAccount("4.1.2.07.001", "Vóley", "INCOME", true, true);

        cadete = createCategory("Cadete", true, categoryAccount);
        cadeteGeneral = insertConcept("MEMBERSHIP", null, null, null, null, cadete, true, true);
        fullMember = createCategory("Activo pleno", true, null);
        insertConcept("MEMBERSHIP", null, null, null, null, fullMember, true, true);

        voley = createDiscipline("Vóley", true);
        sub14 = createGroup(voley, "Sub-14", true, groupAccount);
        sub14General = insertConcept("ACTIVITY", null, null, null, sub14, null, true, true);
        sub14FullMember = insertConcept("ACTIVITY", "Socio pleno", null, null, sub14, fullMember, false, true);
        sub14HalfMonth = insertConcept("ACTIVITY", "Medio mes", null, null, sub14, null, false, true);
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Concepto esporádico: queda activo, con su código y su cuenta, sin grupo ni categoría")
    void conceptoEsporadico() {
        HttpResponse<String> response = staff.post(PATH, createRequest(
                "OTHER", "Alquiler de cancha", "ALQ-01", otherAccount, null, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(PATH + "/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.fullName")).isEqualTo("Alquiler de cancha");
        assertThat(((Number) JsonPath.read(response.body(), "$.account.id")).longValue()).isEqualTo(otherAccount);

        Map<String, Object> row = conceptRow(id);
        assertThat(row.get("charge_type").toString()).isEqualTo("OTHER");
        assertThat(row.get("name")).isEqualTo("Alquiler de cancha");
        assertThat(row.get("code")).isEqualTo("ALQ-01");
        assertThat(((Number) row.get("income_account_id")).longValue()).isEqualTo(otherAccount);
        assertThat(row.get("discipline_group_id")).isNull();
        assertThat(row.get("member_category_id")).isNull();
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(row.get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("Concepto adicional de un grupo: queda activo, del grupo y sin marcar por defecto")
    void conceptoAdicionalDeUnGrupo() {
        HttpResponse<String> response = staff.post(PATH, createRequest(
                "ACTIVITY", "Matrícula", null, null, sub14, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat((String) JsonPath.read(response.body(), "$.fullName")).isEqualTo("Vóley · Sub-14 — Matrícula");
        assertThat(((Number) JsonPath.read(response.body(), "$.group.id")).longValue()).isEqualTo(sub14);
        assertThat((String) JsonPath.read(response.body(), "$.group.discipline.name")).isEqualTo("Vóley");
        assertThat(((Number) JsonPath.read(response.body(), "$.account.id")).longValue()).isEqualTo(groupAccount);

        Map<String, Object> row = conceptRow(id);
        assertThat(row.get("charge_type").toString()).isEqualTo("ACTIVITY");
        assertThat(row.get("name")).isEqualTo("Matrícula");
        assertThat(((Number) row.get("discipline_group_id")).longValue()).isEqualTo(sub14);
        assertThat(row.get("member_category_id")).isNull();
        assertThat(row.get("income_account_id")).as("la cuenta se toma del grupo, no se copia").isNull();
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(row.get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("Tarifa adicional por categoría: queda como la tarifa del grupo para esa categoría")
    void tarifaAdicionalPorCategoria() {
        HttpResponse<String> response = staff.post(PATH, createRequest(
                "ACTIVITY", "Cadete", null, null, sub14, cadete));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) JsonPath.read(response.body(), "$.category.id")).longValue()).isEqualTo(cadete);
        Map<String, Object> row = conceptRow(id);
        assertThat(((Number) row.get("discipline_group_id")).longValue()).isEqualTo(sub14);
        assertThat(((Number) row.get("member_category_id")).longValue()).isEqualTo(cadete);
        assertThat(row.get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("Concepto adicional de una categoría: queda activo, de la categoría y sin marcar por defecto")
    void conceptoAdicionalDeUnaCategoria() {
        HttpResponse<String> response = staff.post(PATH, createRequest(
                "MEMBERSHIP", "Seguro", null, null, null, cadete));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat((String) JsonPath.read(response.body(), "$.fullName")).isEqualTo("Cadete — Seguro");
        assertThat(((Number) JsonPath.read(response.body(), "$.account.id")).longValue()).isEqualTo(categoryAccount);
        Map<String, Object> row = conceptRow(id);
        assertThat(row.get("charge_type").toString()).isEqualTo("MEMBERSHIP");
        assertThat(row.get("name")).isEqualTo("Seguro");
        assertThat(((Number) row.get("member_category_id")).longValue()).isEqualTo(cadete);
        assertThat(row.get("discipline_group_id")).isNull();
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(row.get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("El tipo define qué se pide: los datos que no corresponden o faltan se rechazan")
    void elTipoDefineQueSePide() {
        expectFields(staff.post(PATH, createRequest("OTHER", "Carnet", null, null, null, null)), "code");
        expectFields(staff.post(PATH, createRequest("ACTIVITY", "Matrícula", null, null, null, null)),
                "disciplineGroupId");
        expectFields(staff.post(PATH, createRequest("MEMBERSHIP", "Seguro", null, null, null, null)),
                "memberCategoryId");
        expectFields(staff.post(PATH, createRequest("ACTIVITY", "Matrícula", "MAT-01", null, sub14, null)), "code");
        expectFields(staff.post(PATH, createRequest("MEMBERSHIP", "Seguro", null, otherAccount, null, cadete)),
                "incomeAccountId");
        expectFields(staff.post(PATH, createRequest("OTHER", "Carnet", "CAR-01", null, sub14, null)),
                "disciplineGroupId");
        assertThat(conceptCount()).isEqualTo(5);
    }

    @ParameterizedTest(name = "Agregado obligatorio en los adicionales: sin agregado, en uno de {0}, se rechaza")
    @ValueSource(strings = {"ACTIVITY", "MEMBERSHIP"})
    void agregadoObligatorio(String type) {
        HttpResponse<String> response = staff.post(PATH, createRequest(type, "   ", null, null,
                type.equals("ACTIVITY") ? sub14 : null, type.equals("MEMBERSHIP") ? cadete : null));

        expectFields(response, "name");
        assertThat(conceptCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("Agregado repetido: en el mismo grupo o categoría se rechaza, salvo contra uno inactivo")
    void agregadoRepetido() {
        insertConcept("ACTIVITY", "Hermanos", null, null, sub14, null, false, false); // inactivo
        insertConcept("MEMBERSHIP", "Seguro", null, null, null, cadete, false, true);

        HttpResponse<String> group = staff.post(PATH, createRequest("ACTIVITY", "Medio mes", null, null, sub14, null));
        HttpResponse<String> category = staff.post(PATH, createRequest("MEMBERSHIP", "Seguro", null, null, null, cadete));
        HttpResponse<String> againstInactive = staff.post(PATH,
                createRequest("ACTIVITY", "Hermanos", null, null, sub14, null));

        Errors.verify(group, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(group.body(), "$.details.fields")).containsExactly("name");
        Errors.verify(category, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(category.body(), "$.details.fields")).containsExactly("name");
        assertThat(againstInactive.statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Agregado repetido: el mismo agregado en otro grupo o en otra categoría se acepta")
    void agregadoEnOtroGrupo() {
        long sub16 = createGroup(voley, "Sub-16", true, groupAccount);
        insertConcept("ACTIVITY", null, null, null, sub16, null, true, true);

        assertThat(staff.post(PATH, createRequest("ACTIVITY", "Medio mes", null, null, sub16, null)).statusCode())
                .isEqualTo(201);
        assertThat(staff.post(PATH, createRequest("MEMBERSHIP", "Medio mes", null, null, null, cadete)).statusCode())
                .isEqualTo(201);
    }

    @Test
    @DisplayName("Código repetido: aunque el otro esté inactivo, se rechaza e informa qué concepto lo tiene")
    void codigoRepetido() {
        long carnet = insertConcept("OTHER", "Reposición de carnet", "CAR-02", null, null, null, false, false);

        HttpResponse<String> response = staff.post(PATH, createRequest("OTHER", "Carnet nuevo", "CAR-02", null, null, null));

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("code");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.concept.id")).longValue()).isEqualTo(carnet);
        assertThat((String) JsonPath.read(response.body(), "$.details.concept.fullName"))
                .isEqualTo("Reposición de carnet");
        assertThat(conceptCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("Tarifa por categoría repetida: un grupo con tarifa activa para la categoría no acepta otra")
    void tarifaPorCategoriaRepetida() {
        HttpResponse<String> response = staff.post(PATH,
                createRequest("ACTIVITY", "Pleno con descuento", null, null, sub14, fullMember));

        Errors.verify(response, 409, "DUPLICATE_CATEGORY_RATE");
        assertThat(conceptCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("Esporádico sin cuenta: se acepta")
    void esporadicoSinCuenta() {
        HttpResponse<String> response = staff.post(PATH, createRequest("OTHER", "Colonia de verano", "COL-01",
                null, null, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(conceptRow(id).get("income_account_id")).isNull();
        assertThat((Object) JsonPath.read(response.body(), "$.account")).isNull();
    }

    // ------------------------------------------------------------------
    //  Concepto por defecto
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cambiar el por defecto: en un grupo, el anterior deja de serlo")
    void cambiarElPorDefectoEnUnGrupo() {
        HttpResponse<String> response = staff.post(PATH + "/" + sub14HalfMonth + "/make-default", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isDefault")).isTrue();
        assertThat(conceptRow(sub14HalfMonth).get("is_default")).isEqualTo(true);
        assertThat(conceptRow(sub14General).get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("Cambiar el por defecto: en una categoría, el anterior deja de serlo")
    void cambiarElPorDefectoEnUnaCategoria() {
        long seguro = insertConcept("MEMBERSHIP", "Seguro", null, null, null, cadete, false, true);

        HttpResponse<String> response = staff.post(PATH + "/" + seguro + "/make-default", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(conceptRow(seguro).get("is_default")).isEqualTo(true);
        assertThat(conceptRow(cadeteGeneral).get("is_default")).isEqualTo(false);
    }

    @Test
    @DisplayName("Una tarifa por categoría no es por defecto: marcarla se rechaza y nada cambia")
    void tarifaNoEsPorDefecto() {
        HttpResponse<String> response = staff.post(PATH + "/" + sub14FullMember + "/make-default", "");

        Errors.verify(response, 409, "CANNOT_MAKE_DEFAULT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("CATEGORY_RATE");
        assertThat(conceptRow(sub14FullMember).get("is_default")).isEqualTo(false);
        assertThat(conceptRow(sub14General).get("is_default")).isEqualTo(true);
    }

    @Test
    @DisplayName("Solo un concepto activo es por defecto: marcar uno inactivo se rechaza")
    void soloUnConceptoActivoEsPorDefecto() {
        long inactive = insertConcept("ACTIVITY", "Hermanos", null, null, sub14, null, false, false);

        HttpResponse<String> response = staff.post(PATH + "/" + inactive + "/make-default", "");

        Errors.verify(response, 409, "CANNOT_MAKE_DEFAULT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(conceptRow(sub14General).get("is_default")).isEqualTo(true);
    }

    // ------------------------------------------------------------------
    //  Edición
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar un esporádico: se guardan el nombre, el código y la cuenta nuevos")
    void editarUnEsporadico() {
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", null, null, null, false, true);

        HttpResponse<String> response = staff.put(PATH + "/" + id,
                editRequest("Alquiler de cancha", "ALQ-02", otherAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = conceptRow(id);
        assertThat(row.get("name")).isEqualTo("Alquiler de cancha");
        assertThat(row.get("code")).isEqualTo("ALQ-02");
        assertThat(((Number) row.get("income_account_id")).longValue()).isEqualTo(otherAccount);
    }

    @Test
    @DisplayName("Editar un concepto de grupo o categoría: se guarda el agregado y el nombre completo lo refleja")
    void editarUnConceptoDeGrupoOCategoria() {
        HttpResponse<String> response = staff.put(PATH + "/" + sub14HalfMonth, editRequest("Media cuota", null, null));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.fullName")).isEqualTo("Vóley · Sub-14 — Media cuota");
        assertThat(conceptRow(sub14HalfMonth).get("name")).isEqualTo("Media cuota");
    }

    @Test
    @DisplayName("Editar: el código o el agregado repetidos también se rechazan al editar")
    void repetidoAlEditar() {
        insertConcept("OTHER", "Alquiler de cancha", "ALQ-01", null, null, null, false, true);
        long carnet = insertConcept("OTHER", "Carnet", "CAR-01", null, null, null, false, true);

        HttpResponse<String> code = staff.put(PATH + "/" + carnet, editRequest("Carnet", "ALQ-01", null));
        HttpResponse<String> name = staff.put(PATH + "/" + sub14HalfMonth, editRequest("Socio pleno", null, null));

        Errors.verify(code, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(code.body(), "$.details.fields")).containsExactly("code");
        Errors.verify(name, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(name.body(), "$.details.fields")).containsExactly("name");
        assertThat(conceptRow(carnet).get("code")).isEqualTo("CAR-01");
        assertThat(conceptRow(sub14HalfMonth).get("name")).isEqualTo("Medio mes");
    }

    @Test
    @DisplayName("La cuenta del grupo no se edita desde acá: mandar una cuenta en un concepto de grupo se rechaza")
    void laCuentaDelGrupoNoSeEdita() {
        HttpResponse<String> response = staff.put(PATH + "/" + sub14HalfMonth,
                editRequest("Medio mes", null, otherAccount));

        expectFields(response, "incomeAccountId");
        assertThat(conceptRow(sub14HalfMonth).get("income_account_id")).isNull();
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM discipline_groups WHERE id = ?",
                Long.class, sub14)).isEqualTo(groupAccount);
    }

    @Test
    @DisplayName("Lo que no se edita: al editar una tarifa no cambian su tipo, su grupo ni su categoría")
    void loQueNoSeEdita() {
        HttpResponse<String> response = staff.put(PATH + "/" + sub14FullMember, editRequest("Pleno", null, null));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = conceptRow(sub14FullMember);
        assertThat(row.get("charge_type").toString()).isEqualTo("ACTIVITY");
        assertThat(((Number) row.get("discipline_group_id")).longValue()).isEqualTo(sub14);
        assertThat(((Number) row.get("member_category_id")).longValue()).isEqualTo(fullMember);
    }

    @Test
    @DisplayName("Renombrar no cambia lo emitido: la descripción de los cargos sigue igual")
    void renombrarNoCambiaLoEmitido() {
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", null, null, null, false, true);
        long charge = createOtherCharge(id, otherAccount, "Alquiler - Marzo 2026", "PENDING");

        HttpResponse<String> response = staff.put(PATH + "/" + id, editRequest("Alquiler de cancha", "ALQ-01", null));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT description FROM charges WHERE id = ?", String.class, charge))
                .isEqualTo("Alquiler - Marzo 2026");
    }

    @Test
    @DisplayName("Cambiar la cuenta no cambia lo emitido: los cargos siguen en la cuenta anterior")
    void cambiarLaCuentaNoCambiaLoEmitido() {
        long newAccount = createPlanAccount("4.2.1.02.001", "Torneos y eventos", "INCOME", true, true);
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", otherAccount, null, null, false, true);
        long charge = createOtherCharge(id, otherAccount, "Alquiler - Marzo 2026", "PENDING");

        HttpResponse<String> response = staff.put(PATH + "/" + id, editRequest("Alquiler", "ALQ-01", newAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) conceptRow(id).get("income_account_id")).longValue()).isEqualTo(newAccount);
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM charges WHERE id = ?", Long.class, charge))
                .isEqualTo(otherAccount);
    }

    // ------------------------------------------------------------------
    //  Desactivación y reactivación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar: el concepto queda inactivo")
    void desactivar() {
        HttpResponse<String> response = staff.post(PATH + "/" + sub14HalfMonth + "/deactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
        assertThat(conceptRow(sub14HalfMonth).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Desactivar el por defecto: se rechaza y el concepto sigue activo")
    void desactivarElPorDefecto() {
        HttpResponse<String> response = staff.post(PATH + "/" + cadeteGeneral + "/deactivate", "");

        Errors.verify(response, 409, "CANNOT_DEACTIVATE");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("DEFAULT");
        assertThat(conceptRow(cadeteGeneral).get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Desactivar concepto de inscripción: el configurado como inscripción no se puede desactivar")
    void desactivarConceptoDeInscripcion() {
        long enrollment = insertConcept("OTHER", "Inscripción", "INS-01", otherAccount, null, null, false, true);
        jdbc.update("UPDATE club_settings SET enrollment_concept_id = ? WHERE id = 1", enrollment);

        HttpResponse<String> response = staff.post(PATH + "/" + enrollment + "/deactivate", "");

        Errors.verify(response, 409, "CANNOT_DEACTIVATE");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("ENROLLMENT_CONCEPT");
        assertThat(conceptRow(enrollment).get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Reactivar: vuelve a estar activo, sin marcarse como por defecto")
    void reactivar() {
        // Inactivo y todavía marcado por defecto (fue el general antes de desactivarlo).
        long old = insertConcept("ACTIVITY", "Cuota vieja", null, null, sub14, null, true, false);

        HttpResponse<String> response = staff.post(PATH + "/" + old + "/reactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat((Boolean) JsonPath.read(response.body(), "$.isDefault")).isFalse();
        assertThat(conceptRow(old).get("is_active")).isEqualTo(true);
        assertThat(conceptRow(old).get("is_default")).isEqualTo(false);
        assertThat(conceptRow(sub14General).get("is_default")).isEqualTo(true);
    }

    @Test
    @DisplayName("Reactivar una tarifa ocupada: si la categoría ya tiene otra tarifa activa en el grupo, se rechaza")
    void reactivarUnaTarifaOcupada() {
        long old = insertConcept("ACTIVITY", "Pleno viejo", null, null, sub14, fullMember, false, false);

        HttpResponse<String> response = staff.post(PATH + "/" + old + "/reactivate", "");

        Errors.verify(response, 409, "DUPLICATE_CATEGORY_RATE");
        assertThat(conceptRow(old).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Reactivar con el agregado ocupado: si ya hay otro activo con el mismo agregado, se rechaza")
    void reactivarConElAgregadoOcupado() {
        long old = insertConcept("ACTIVITY", "Medio mes", null, null, sub14, null, false, false);

        HttpResponse<String> response = staff.post(PATH + "/" + old + "/reactivate", "");

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(conceptRow(old).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Reactivar con el grupo o la categoría inactivos: se rechaza")
    void reactivarConGrupoOCategoriaInactivos() {
        long matricula = insertConcept("ACTIVITY", "Matrícula", null, null, sub14, null, false, false);
        long seguro = insertConcept("MEMBERSHIP", "Seguro", null, null, null, cadete, false, false);
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", sub14);
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", cadete);

        HttpResponse<String> group = staff.post(PATH + "/" + matricula + "/reactivate", "");
        HttpResponse<String> category = staff.post(PATH + "/" + seguro + "/reactivate", "");

        Errors.verify(group, 409, "GROUP_INACTIVE");
        assertThat((String) JsonPath.read(group.body(), "$.details.reason")).isEqualTo("GROUP");
        Errors.verify(category, 409, "CATEGORY_INACTIVE");
        assertThat(conceptRow(matricula).get("is_active")).isEqualTo(false);
        assertThat(conceptRow(seguro).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Desactivar no cambia lo emitido: los cargos pendientes siguen pendientes y con el mismo importe")
    void desactivarNoCambiaLoEmitido() {
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", otherAccount, null, null, false, true);
        long charge = createOtherCharge(id, otherAccount, "Alquiler - Marzo 2026", "PENDING");

        HttpResponse<String> response = staff.post(PATH + "/" + id + "/deactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap("SELECT status, amount FROM charges WHERE id = ?", charge);
        assertThat(row.get("status").toString()).isEqualTo("PENDING");
        assertThat(decimal(row.get("amount"))).isEqualByComparingTo("25000");
    }

    // ------------------------------------------------------------------
    //  Validaciones de lo desactivado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Se valida igual al confirmar: con el grupo o su disciplina desactivados, se rechaza")
    void grupoODisciplinaDesactivados() {
        jdbc.update("UPDATE disciplines SET is_active = false WHERE id = ?", voley);
        HttpResponse<String> discipline = staff.post(PATH, createRequest("ACTIVITY", "Matrícula", null, null, sub14, null));
        jdbc.update("UPDATE disciplines SET is_active = true WHERE id = ?", voley);
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", sub14);
        HttpResponse<String> group = staff.post(PATH, createRequest("ACTIVITY", "Matrícula", null, null, sub14, null));

        Errors.verify(discipline, 409, "GROUP_INACTIVE");
        assertThat((String) JsonPath.read(discipline.body(), "$.details.reason")).isEqualTo("DISCIPLINE");
        Errors.verify(group, 409, "GROUP_INACTIVE");
        assertThat((String) JsonPath.read(group.body(), "$.details.reason")).isEqualTo("GROUP");
        assertThat(conceptCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("Se valida igual al confirmar: con la categoría desactivada, se rechaza")
    void categoriaDesactivada() {
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", cadete);

        HttpResponse<String> membership = staff.post(PATH, createRequest("MEMBERSHIP", "Seguro", null, null, null, cadete));
        HttpResponse<String> rate = staff.post(PATH, createRequest("ACTIVITY", "Cadete", null, null, sub14, cadete));

        Errors.verify(membership, 409, "CATEGORY_INACTIVE");
        Errors.verify(rate, 409, "CATEGORY_INACTIVE");
        assertThat(conceptCount()).isEqualTo(5);
    }

    @ParameterizedTest(name = "Se valida igual al confirmar: la cuenta del esporádico, {0}")
    @ValueSource(strings = {"INACTIVE", "NOT_POSTABLE", "NOT_INCOME"})
    void cuentaInvalida(String reason) {
        long account = switch (reason) {
            case "INACTIVE" -> createPlanAccount("4.2.1.01.009", "Alquiler viejo", "INCOME", true, false);
            case "NOT_POSTABLE" -> createPlanAccount("4.2.1.01.000", "Instalaciones", "INCOME", false, true);
            default -> createPlanAccount("5.1.1.01.001", "Gastos varios", "EXPENSE", true, true);
        };

        HttpResponse<String> response = staff.post(PATH, createRequest("OTHER", "Alquiler", "ALQ-01", account, null, null));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(conceptCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("Se valida igual al confirmar: al editar un esporádico con una cuenta inactiva, se rechaza")
    void cuentaInvalidaAlEditar() {
        long inactive = createPlanAccount("4.2.1.01.009", "Alquiler viejo", "INCOME", true, false);
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", otherAccount, null, null, false, true);

        HttpResponse<String> response = staff.put(PATH + "/" + id, editRequest("Alquiler", "ALQ-01", inactive));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(((Number) conceptRow(id).get("income_account_id")).longValue()).isEqualTo(otherAccount);
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ver el catálogo: nombre completo, tipo, precio vigente, cuenta que usa y si es el por defecto")
    void verElCatalogo() {
        long alquiler = insertConcept("OTHER", "Alquiler de cancha", "ALQ-01", otherAccount, null, null, false, true);
        createPrice(alquiler, "20000", today.minusMonths(3));
        createPrice(alquiler, "25000", today.minusDays(1));
        createPrice(alquiler, "30000", today.plusMonths(1)); // todavía no rige
        createPrice(sub14General, "13000", today.minusMonths(1));

        String body = staff.get(PATH).body();

        Map<String, Object> a = findById(body, alquiler);
        assertThat(a.get("chargeType")).isEqualTo("OTHER");
        assertThat(a.get("code")).isEqualTo("ALQ-01");
        assertThat(a.get("fullName")).isEqualTo("Alquiler de cancha");
        assertThat(decimal(a.get("currentPrice"))).isEqualByComparingTo("25000");
        assertThat(((Number) ((Map<String, Object>) a.get("account")).get("id")).longValue()).isEqualTo(otherAccount);
        assertThat(a.get("isDefault")).isEqualTo(false);

        Map<String, Object> g = findById(body, sub14General);
        assertThat(g.get("chargeType")).isEqualTo("ACTIVITY");
        assertThat(g.get("name")).isNull();
        assertThat(g.get("fullName")).isEqualTo("Vóley · Sub-14");
        assertThat(g.get("isDefault")).isEqualTo(true);
        assertThat(decimal(g.get("currentPrice"))).isEqualByComparingTo("13000");
        Map<String, Object> account = (Map<String, Object>) g.get("account");
        assertThat(((Number) account.get("id")).longValue()).isEqualTo(groupAccount);
        assertThat(account.get("numberCode")).isEqualTo("4.1.2.07.001");
        assertThat(account.get("name")).isEqualTo("Vóley");

        Map<String, Object> rate = findById(body, sub14FullMember);
        assertThat(rate.get("fullName")).isEqualTo("Vóley · Sub-14 — Socio pleno");
        assertThat(((Map<String, Object>) rate.get("category")).get("name")).isEqualTo("Activo pleno");
        assertThat(rate.get("currentPrice")).isNull();

        Map<String, Object> c = findById(body, cadeteGeneral);
        assertThat(c.get("chargeType")).isEqualTo("MEMBERSHIP");
        assertThat(c.get("fullName")).isEqualTo("Cadete");
        assertThat(((Number) ((Map<String, Object>) c.get("account")).get("id")).longValue()).isEqualTo(categoryAccount);
        assertThat(c.get("isDefault")).isEqualTo(true);
    }

    @Test
    @DisplayName("Filtrar: por tipo y por disciplina, con los inactivos marcados")
    void filtrar() {
        long natacion = createDiscipline("Natación", true);
        long escuelita = createGroup(natacion, "Escuelita", true, null);
        long natacionGeneral = insertConcept("ACTIVITY", null, null, null, escuelita, null, true, true);
        long inactive = insertConcept("ACTIVITY", "Hermanos", null, null, sub14, null, false, false);
        long alquiler = insertConcept("OTHER", "Alquiler", "ALQ-01", null, null, null, false, true);

        List<Integer> activity = JsonPath.read(staff.get(PATH + "?type=ACTIVITY").body(), "$[*].id");
        List<Integer> ofVoley = JsonPath.read(staff.get(PATH + "?type=ACTIVITY&disciplineId=" + voley).body(), "$[*].id");
        String other = staff.get(PATH + "?type=OTHER").body();

        assertThat(activity).extracting(Integer::longValue)
                .containsExactlyInAnyOrder(sub14General, sub14FullMember, sub14HalfMonth, inactive, natacionGeneral);
        assertThat(ofVoley).extracting(Integer::longValue)
                .containsExactlyInAnyOrder(sub14General, sub14FullMember, sub14HalfMonth, inactive);
        assertThat((List<Integer>) JsonPath.read(other, "$[*].id")).extracting(Integer::longValue)
                .containsExactly(alquiler);
        assertThat(findById(staff.get(PATH + "?type=ACTIVITY").body(), inactive).get("isActive")).isEqualTo(false);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede cambiar nada, el administrador sí")
    void soloSecretariaYAdministrador() {
        long inactive = insertConcept("ACTIVITY", "Hermanos", null, null, sub14, null, false, false);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(accountant.post(PATH, createRequest("OTHER", "Carnet", "CAR-01", null, null, null)),
                403, "FORBIDDEN");
        Errors.verify(accountant.put(PATH + "/" + sub14HalfMonth, editRequest("Otro", null, null)), 403, "FORBIDDEN");
        Errors.verify(accountant.post(PATH + "/" + sub14HalfMonth + "/make-default", ""), 403, "FORBIDDEN");
        Errors.verify(accountant.post(PATH + "/" + sub14HalfMonth + "/deactivate", ""), 403, "FORBIDDEN");
        Errors.verify(accountant.post(PATH + "/" + inactive + "/reactivate", ""), 403, "FORBIDDEN");
        assertThat(conceptCount()).isEqualTo(6);
        assertThat(conceptRow(sub14HalfMonth).get("name")).isEqualTo("Medio mes");
        assertThat(conceptRow(sub14HalfMonth).get("is_active")).isEqualTo(true);
        assertThat(conceptRow(inactive).get("is_active")).isEqualTo(false);

        assertThat(loggedIn("admin@gmail.com").post(PATH,
                createRequest("OTHER", "Carnet", "CAR-01", null, null, null)).statusCode()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado abierto: el contador puede ver el catálogo")
    void listadoAbierto() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");

        HttpResponse<String> response = loggedIn("contador@gmail.com").get(PATH);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findById(response.body(), sub14General).get("fullName")).isEqualTo("Vóley · Sub-14");
    }

    @Test
    @DisplayName("Esporádico como tarifa por defecto: marcarlo se rechaza con el motivo OTHER")
    void esporadicoNoEsPorDefecto() {
        long id = insertConcept("OTHER", "Alquiler", "ALQ-01", null, null, null, false, true);

        HttpResponse<String> response = staff.post(PATH + "/" + id + "/make-default", "");

        Errors.verify(response, 409, "CANNOT_MAKE_DEFAULT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("OTHER");
    }

    @Test
    @DisplayName("Concepto inexistente: editar responde 404 CONCEPT_NOT_FOUND")
    void conceptoInexistente() {
        Errors.verify(staff.put(PATH + "/9999", editRequest("Otro", null, null)), 404, "CONCEPT_NOT_FOUND");
        Errors.verify(staff.post(PATH + "/9999/deactivate", ""), 404, "CONCEPT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: crear responde 401 UNAUTHENTICATED")
    void sinSesion() {
        HttpResponse<String> response = new Client(port).post(PATH,
                createRequest("OTHER", "Carnet", "CAR-01", null, null, null));

        Errors.verify(response, 401, "UNAUTHENTICATED");
        assertThat(conceptCount()).isEqualTo(5);
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (pedidos y datos con SQL directo)
    // ------------------------------------------------------------------

    private static String json(Object value) {
        if (value == null) {
            return "null";
        }
        return value instanceof String text ? "\"" + text + "\"" : value.toString();
    }

    private static String createRequest(String type, String name, String code, Long accountId, Long groupId,
            Long categoryId) {
        return """
                { "chargeType": %s, "name": %s, "code": %s, "incomeAccountId": %s,
                  "disciplineGroupId": %s, "memberCategoryId": %s }
                """.formatted(json(type), json(name), json(code), json(accountId), json(groupId), json(categoryId));
    }

    private static String editRequest(String name, String code, Long accountId) {
        return """
                { "name": %s, "code": %s, "incomeAccountId": %s }
                """.formatted(json(name), json(code), json(accountId));
    }

    private void expectFields(HttpResponse<String> response, String field) {
        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains(field);
    }

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createPlanAccount(String numberCode, String name, String type, boolean postable, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, CAST(? AS account_type), ?, ?) RETURNING id",
                Long.class, numberCode, name, type, postable, active);
    }

    private long createCategory(String name, boolean active, Long accountId) {
        return jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active, income_account_id) VALUES (?, ?, ?) RETURNING id",
                Long.class, name, active, accountId);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) "
                        + "VALUES (?, 'tabler:ball-volleyball', '#B45309', ?) RETURNING id",
                Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, boolean active, Long accountId) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, active, accountId);
    }

    private long insertConcept(String type, String name, String code, Long accountId, Long groupId, Long categoryId,
            boolean isDefault, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, name, code, income_account_id, discipline_group_id, "
                        + "member_category_id, is_default, is_active) "
                        + "VALUES (CAST(? AS charge_type), ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, type, name, code, accountId, groupId, categoryId, isDefault, active);
    }

    private void createPrice(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, CAST(? AS numeric), ?)",
                conceptId, amount, java.sql.Date.valueOf(validFrom));
    }

    /** Un cargo esporádico de $25.000 a un socio nuevo. Devuelve el id del cargo. */
    private long createOtherCharge(long conceptId, long accountId, String description, String status) {
        int number = nextMemberNumber++;
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Socio', ?) RETURNING id",
                Long.class, "Número " + number);
        long member = jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, number, cadete);
        long period = jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) VALUES (2026, 3, DATE '2026-03-10') "
                        + "ON CONFLICT (year, month) DO UPDATE SET due_date = EXCLUDED.due_date RETURNING id",
                Long.class);
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, concept_id, "
                        + "description, amount, income_account_id, status) "
                        + "VALUES (?, ?, ?, 'OTHER', ?, ?, 25000, ?, CAST(? AS charge_status)) RETURNING id",
                Long.class, period, member, person, conceptId, description, accountId, status);
    }

    private Map<String, Object> conceptRow(long id) {
        return jdbc.queryForMap("SELECT * FROM billable_concepts WHERE id = ?", id);
    }

    private int conceptCount() {
        return jdbc.queryForObject("SELECT count(*) FROM billable_concepts", Integer.class);
    }

    private Map<String, Object> findById(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + id + ")]");
        assertThat(found).as("el concepto %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    /** Convierte un número (entero, decimal o texto) a BigDecimal para comparar importes. */
    private BigDecimal decimal(Object value) {
        assertThat(value).as("importe").isNotNull();
        return new BigDecimal(value.toString());
    }
}
