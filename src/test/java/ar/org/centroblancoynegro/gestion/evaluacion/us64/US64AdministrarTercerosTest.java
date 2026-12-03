package ar.org.centroblancoynegro.gestion.evaluacion.us64;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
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
 * Tests ocultos de la US-64 · Administrar terceros.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles" es de la pantalla y
 * va en la lista de verificación del frontend, igual que mostrar el CUIT con
 * guiones y volver a la primera página al buscar.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-64 · Administrar terceros")
class US64AdministrarTercerosTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión ya iniciada. */
    Client staff;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (terceros, profesores, movimientos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, billing_periods "
                + "RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = new Client(port);
        assertThat(staff.login("secretaria@gmail.com", PASSWORD).statusCode()).isEqualTo(204);
    }

    // ------------------------------------------------------------------
    //  Ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: trae activos e inactivos con razón social, CUIT, persona vinculada y estado")
    void listado() {
        long person = createPerson("Juan Carlos", "Medina", "23456789", "jc@correo.com", null, null);
        long linked = createThirdParty("Medina Instalaciones", "20234567891", person, true);
        long inactive = createThirdParty("Imprenta Grafica Sur", "30685412372", null, false);

        HttpResponse<String> response = staff.get("/api/third-parties");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> l = findInPage(response.body(), linked);
        assertThat(l.get("legalName")).isEqualTo("Medina Instalaciones");
        assertThat(l.get("taxId")).isEqualTo("20234567891");
        assertThat(l.get("isActive")).isEqualTo(true);
        Map<String, Object> p = (Map<String, Object>) l.get("person");
        assertThat(((Number) p.get("id")).longValue()).isEqualTo(person);
        assertThat(p.get("firstName")).isEqualTo("Juan Carlos");
        assertThat(p.get("lastName")).isEqualTo("Medina");

        Map<String, Object> i = findInPage(response.body(), inactive);
        assertThat(i.get("person")).isNull();
        assertThat(i.get("isActive")).isEqualTo(false);
    }

    @Test
    @DisplayName("Buscar: por parte de la razón social, sin distinguir mayúsculas")
    void buscarPorRazonSocial() {
        createThirdParty("Ferreteria Norte", null, null, true);
        createThirdParty("Corralon del Sur", null, null, true);

        HttpResponse<String> response = staff.get("/api/third-parties?search=FERRE");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(legalNames(response.body())).containsExactly("Ferreteria Norte");
        assertThat(total(response.body())).isEqualTo(1);
    }

    @ParameterizedTest(name = "Buscar: por parte del CUIT escrita como \"{0}\"")
    @ValueSource(strings = {"30-714", "714523"})
    void buscarPorCuit(String search) {
        createThirdParty("Ferreteria Norte", "30714523986", null, true);
        createThirdParty("Corralon del Sur", "30709812345", null, true);

        HttpResponse<String> response = staff.get("/api/third-parties?search=" + search);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(legalNames(response.body())).containsExactly("Ferreteria Norte");
    }

    @Test
    @DisplayName("Páginas: la primera página trae 25, ordenados por razón social, y el total")
    void paginas() {
        createNumberedThirdParties("Tercero", 30);

        HttpResponse<String> response = staff.get("/api/third-parties");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(legalNames(response.body())).containsExactlyElementsOf(names("Tercero", 1, 25));
        assertThat(total(response.body())).isEqualTo(30);
        assertThat(((Number) JsonPath.read(response.body(), "$.page")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(response.body(), "$.size")).intValue()).isEqualTo(25);
    }

    @Test
    @DisplayName("Cambiar de página: la siguiente trae los que siguen, sin repetir ni saltear")
    void cambiarDePagina() {
        createNumberedThirdParties("Tercero", 30);

        HttpResponse<String> first = staff.get("/api/third-parties?page=0&size=25");
        HttpResponse<String> second = staff.get("/api/third-parties?page=1&size=25");

        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(legalNames(second.body())).containsExactlyElementsOf(names("Tercero", 26, 30));
        List<String> all = new ArrayList<>(legalNames(first.body()));
        all.addAll(legalNames(second.body()));
        assertThat(all).containsExactlyElementsOf(names("Tercero", 1, 30));
    }

    @Test
    @DisplayName("Tamaño de página: con 50 o 100 por página se muestran hasta esa cantidad")
    void tamanoDePagina() {
        createNumberedThirdParties("Tercero", 60);

        HttpResponse<String> fifty = staff.get("/api/third-parties?page=0&size=50");
        HttpResponse<String> hundred = staff.get("/api/third-parties?page=0&size=100");

        assertThat(fifty.statusCode()).isEqualTo(200);
        assertThat(legalNames(fifty.body())).containsExactlyElementsOf(names("Tercero", 1, 50));
        assertThat(hundred.statusCode()).isEqualTo(200);
        assertThat(legalNames(hundred.body())).containsExactlyElementsOf(names("Tercero", 1, 60));
    }

    @Test
    @DisplayName("Buscar con páginas: el total y las páginas cuentan solo los que coinciden")
    void buscarConPaginas() {
        createNumberedThirdParties("Proveedor", 30);
        createNumberedThirdParties("Anunciante", 5);

        HttpResponse<String> first = staff.get("/api/third-parties?search=proveedor&page=0&size=25");
        HttpResponse<String> second = staff.get("/api/third-parties?search=proveedor&page=1&size=25");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(total(first.body())).isEqualTo(30);
        assertThat(legalNames(first.body())).containsExactlyElementsOf(names("Proveedor", 1, 25));
        assertThat(legalNames(second.body())).containsExactlyElementsOf(names("Proveedor", 26, 30));
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: con solo la razón social queda creado y activo")
    void altaValida() {
        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Ferreteria Norte", "taxId": null, "personId": null,
                  "email": "ventas@ferreterianorte.com", "phone": "351 472-3310",
                  "address": "Av. Colon 2240", "notes": "Entregan los martes" }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/third-parties/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.legalName")).isEqualTo("Ferreteria Norte");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM third_parties WHERE id = ?", id);
        assertThat(row.get("legal_name")).isEqualTo("Ferreteria Norte");
        assertThat(row.get("email")).isEqualTo("ventas@ferreterianorte.com");
        assertThat(row.get("phone")).isEqualTo("351 472-3310");
        assertThat(row.get("address")).isEqualTo("Av. Colon 2240");
        assertThat(row.get("notes")).isEqualTo("Entregan los martes");
        assertThat(row.get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Sin CUIT: se crea igual, aunque ya exista otro tercero sin CUIT")
    void sinCuit() {
        createThirdParty("Kiosco La Esquina", null, null, true);

        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Rifa del club", "taxId": null, "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(taxIdInDatabase(id)).isNull();
    }

    @Test
    @DisplayName("CUIT sin guiones: al crear con guiones se guarda solo con los números")
    void cuitSinGuionesAlCrear() {
        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Ferreteria Norte", "taxId": "30-71452398-6", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(taxIdInDatabase(id)).isEqualTo("30714523986");
        assertThat((String) JsonPath.read(response.body(), "$.taxId")).isEqualTo("30714523986");
    }

    @Test
    @DisplayName("CUIT sin guiones: al editar con guiones se guarda solo con los números")
    void cuitSinGuionesAlEditar() {
        long id = createThirdParty("Ferreteria Norte", null, null, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Ferreteria Norte", "taxId": "30-71452398-6", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(taxIdInDatabase(id)).isEqualTo("30714523986");
    }

    @ParameterizedTest(name = "CUIT de 11 dígitos: al crear se rechaza \"{0}\"")
    @ValueSource(strings = {"30-7145239-6", "3071452398A", "307145239861"})
    void cuitDe11DigitosAlCrear(String taxId) {
        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Ferreteria Norte", "taxId": "%s", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """.formatted(taxId));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly("taxId");
        assertThat(thirdPartyCount()).isZero();
    }

    @Test
    @DisplayName("CUIT de 11 dígitos: al editar se rechaza y el CUIT no cambia")
    void cuitDe11DigitosAlEditar() {
        long id = createThirdParty("Ferreteria Norte", "30714523986", null, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Ferreteria Norte", "taxId": "3071452398", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly("taxId");
        assertThat(taxIdInDatabase(id)).isEqualTo("30714523986");
    }

    @Test
    @DisplayName("CUIT repetido: se rechaza aunque lo tenga un inactivo y esté escrito con guiones")
    void cuitRepetido() {
        long existing = createThirdParty("Imprenta Grafica Sur", "30714523986", null, false);

        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Ferreteria Norte", "taxId": "30-71452398-6", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_TAX_ID");
        verifyReportedThirdParty(response.body(), existing, "Imprenta Grafica Sur");
        assertThat(thirdPartyCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Datos obligatorios: sin razón social se rechaza y se señala el campo")
    void datosObligatorios() {
        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "   ", "taxId": null, "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactly("legalName");
        assertThat(thirdPartyCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Vínculo con una persona
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Vincular: el tercero queda vinculado a la persona elegida")
    void vincular() {
        long person = createPerson("Juan Carlos", "Medina", "23456789", "jc@correo.com", "351 488-9021", null);

        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": %d,
                  "email": null, "phone": null, "address": null, "notes": null }
                """.formatted(person));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(((Number) JsonPath.read(response.body(), "$.person.id")).longValue()).isEqualTo(person);
        assertThat(personIdInDatabase(id)).isEqualTo(person);
    }

    @Test
    @DisplayName("Persona ya vinculada: se rechaza y se informa a qué tercero está vinculada")
    void personaYaVinculada() {
        long person = createPerson("Hector Daniel", "Rios", "20187442", null, null, null);
        long existing = createThirdParty("Transportes Rios", null, person, true);

        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Rios Fletes", "taxId": null, "personId": %d,
                  "email": null, "phone": null, "address": null, "notes": null }
                """.formatted(person));

        Errors.verify(response, 409, "PERSON_ALREADY_LINKED");
        verifyReportedThirdParty(response.body(), existing, "Transportes Rios");
        assertThat(thirdPartyCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Contacto de la persona: un tercero vinculado muestra el contacto de la persona y no uno propio")
    void contactoDeLaPersona() {
        long person = createPerson("Juan Carlos", "Medina", "23456789",
                "jc@correo.com", "351 488-9021", "Bv. Los Andes 1150");
        long id = createThirdParty("Medina Instalaciones", null, person, true);

        HttpResponse<String> response = staff.get("/api/third-parties/" + id);

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(response.body(), "$");
        assertThat(body.get("email")).isNull();
        assertThat(body.get("phone")).isNull();
        assertThat(body.get("address")).isNull();
        assertThat((String) JsonPath.read(response.body(), "$.person.email")).isEqualTo("jc@correo.com");
        assertThat((String) JsonPath.read(response.body(), "$.person.phone")).isEqualTo("351 488-9021");
        assertThat((String) JsonPath.read(response.body(), "$.person.address")).isEqualTo("Bv. Los Andes 1150");
        assertThat((String) JsonPath.read(response.body(), "$.person.documentNumber")).isEqualTo("23456789");
    }

    @Test
    @DisplayName("Nunca dos contactos: si se manda contacto propio junto con la persona, no se guarda")
    void nuncaDosContactos() {
        long person = createPerson("Juan Carlos", "Medina", "23456789", "jc@correo.com", null, null);

        HttpResponse<String> response = staff.post("/api/third-parties", """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": %d,
                  "email": "otro@correo.com", "phone": "351 000-0000", "address": "Calle Falsa 123",
                  "notes": null }
                """.formatted(person));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        verifyNoOwnContact(id);
        assertThat((String) JsonPath.read(response.body(), "$.person.email")).isEqualTo("jc@correo.com");
    }

    @Test
    @DisplayName("Vincular un tercero con contacto: su contacto propio se borra")
    void vincularUnTerceroConContacto() {
        long id = createThirdParty("Medina Instalaciones", null, null, true);
        jdbc.update("UPDATE third_parties SET email = 'viejo@correo.com', phone = '351 111-1111', "
                + "address = 'Calle Vieja 1' WHERE id = ?", id);
        long person = createPerson("Juan Carlos", "Medina", "23456789", "jc@correo.com", null, null);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": %d,
                  "email": "viejo@correo.com", "phone": "351 111-1111", "address": "Calle Vieja 1",
                  "notes": null }
                """.formatted(person));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(personIdInDatabase(id)).isEqualTo(person);
        verifyNoOwnContact(id);
    }

    @Test
    @DisplayName("Quitar el vínculo: el tercero queda sin persona")
    void quitarElVinculo() {
        long person = createPerson("Juan Carlos", "Medina", "23456789", null, null, null);
        long id = createThirdParty("Medina Instalaciones", null, person, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(personIdInDatabase(id)).isNull();
    }

    @Test
    @DisplayName("Contacto al quitar el vínculo: queda vacío (no se copia el de la persona) y se puede cargar")
    void contactoAlQuitarElVinculo() {
        long person = createPerson("Juan Carlos", "Medina", "23456789",
                "jc@correo.com", "351 488-9021", "Bv. Los Andes 1150");
        long id = createThirdParty("Medina Instalaciones", null, person, true);

        HttpResponse<String> unlink = staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);
        assertThat(unlink.statusCode()).isEqualTo(200);
        verifyNoOwnContact(id);

        HttpResponse<String> withContact = staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones", "taxId": null, "personId": null,
                  "email": "ventas@medina.com", "phone": "351 222-3333", "address": "Av. Velez 50",
                  "notes": null }
                """);
        assertThat(withContact.statusCode()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT email, phone, address FROM third_parties WHERE id = ?", id);
        assertThat(row.get("email")).isEqualTo("ventas@medina.com");
        assertThat(row.get("phone")).isEqualTo("351 222-3333");
        assertThat(row.get("address")).isEqualTo("Av. Velez 50");
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar datos: queda con la razón social, el CUIT, las notas y el contacto nuevos")
    void editarDatos() {
        long id = createThirdParty("Ferreteria Rios", "30714523986", null, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Ferreteria Rios Hnos.", "taxId": "30709812345", "personId": null,
                  "email": "ventas@rioshnos.com", "phone": "351 472-0000", "address": "Av. Colon 2250",
                  "notes": "Pedir factura A" }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.legalName")).isEqualTo("Ferreteria Rios Hnos.");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM third_parties WHERE id = ?", id);
        assertThat(row.get("legal_name")).isEqualTo("Ferreteria Rios Hnos.");
        assertThat(row.get("tax_id")).isEqualTo("30709812345");
        assertThat(row.get("email")).isEqualTo("ventas@rioshnos.com");
        assertThat(row.get("phone")).isEqualTo("351 472-0000");
        assertThat(row.get("address")).isEqualTo("Av. Colon 2250");
        assertThat(row.get("notes")).isEqualTo("Pedir factura A");
    }

    @Test
    @DisplayName("CUIT repetido al editar: se rechaza aunque esté escrito con guiones, y se informa quién lo tiene")
    void cuitRepetidoAlEditar() {
        long existing = createThirdParty("Imprenta Grafica Sur", "30714523986", null, true);
        long id = createThirdParty("Ferreteria Norte", "30709812345", null, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Ferreteria Norte", "taxId": "30-71452398-6", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        Errors.verify(response, 409, "DUPLICATE_TAX_ID");
        verifyReportedThirdParty(response.body(), existing, "Imprenta Grafica Sur");
        assertThat(taxIdInDatabase(id)).isEqualTo("30709812345");
    }

    @Test
    @DisplayName("Su propio CUIT: editar sin cambiarlo no se rechaza, aunque se mande con guiones")
    void suPropioCuit() {
        long id = createThirdParty("Ferreteria Norte", "30714523986", null, true);

        HttpResponse<String> response = staff.put("/api/third-parties/" + id, """
                { "legalName": "Ferreteria Norte S.A.", "taxId": "30-71452398-6", "personId": null,
                  "email": null, "phone": null, "address": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT legal_name FROM third_parties WHERE id = ?",
                String.class, id)).isEqualTo("Ferreteria Norte S.A.");
    }

    // ------------------------------------------------------------------
    //  Desactivar y reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar: queda inactivo")
    void desactivar() {
        long id = createThirdParty("Ferreteria Norte", null, null, true);

        HttpResponse<String> response = staff.post("/api/third-parties/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isFalse();
    }

    @Test
    @DisplayName("Reactivar: vuelve a quedar activo")
    void reactivar() {
        long id = createThirdParty("Imprenta Grafica Sur", null, null, false);

        HttpResponse<String> response = staff.post("/api/third-parties/" + id + "/reactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("La persona no cambia: editar, desactivar y quitar el vínculo no tocan a la persona ni sus roles")
    void laPersonaNoCambia() {
        long person = createPerson("Juan Carlos", "Medina", "23456789",
                "jc@correo.com", "351 488-9021", "Bv. Los Andes 1150");
        long teacher = jdbc.queryForObject(
                "INSERT INTO teachers (person_id) VALUES (?) RETURNING id", Long.class, person);
        long id = createThirdParty("Medina Instalaciones", null, person, true);
        Map<String, Object> before = personRow(person);

        assertThat(staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones SRL", "taxId": null, "personId": %d,
                  "email": null, "phone": null, "address": null, "notes": "Factura C" }
                """.formatted(person)).statusCode()).isEqualTo(200);
        assertThat(staff.post("/api/third-parties/" + id + "/deactivate").statusCode()).isEqualTo(204);
        assertThat(staff.put("/api/third-parties/" + id, """
                { "legalName": "Medina Instalaciones SRL", "taxId": null, "personId": null,
                  "email": null, "phone": null, "address": null, "notes": "Factura C" }
                """).statusCode()).isEqualTo(200);

        assertThat(personRow(person)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT is_active FROM teachers WHERE id = ?",
                Boolean.class, teacher)).isTrue();
    }

    @Test
    @DisplayName("Los movimientos no cambian: al desactivarlo, sus gastos siguen vigentes y a su nombre")
    void losMovimientosNoCambian() {
        long id = createThirdParty("Ferreteria Norte", null, null, true);
        long expense = createExpenseFor(id);

        HttpResponse<String> response = staff.post("/api/third-parties/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT third_party_id, status::text AS status FROM cash_transactions WHERE id = ?", expense);
        assertThat(((Number) row.get("third_party_id")).longValue()).isEqualTo(id);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Sin borrado: un DELETE no borra el tercero")
    void sinBorrado() {
        long id = createThirdParty("Ferreteria Norte", null, null, true);

        HttpResponse<String> response = staff.delete("/api/third-parties/" + id);

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(thirdPartyCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.get("/api/third-parties");

        Errors.verify(response, 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private long createPerson(String firstName, String lastName, String documentNumber,
            String email, String phone, String address) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_number, email, phone, address) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, documentNumber, email, phone, address);
    }

    private long createThirdParty(String legalName, String taxId, Long personId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO third_parties (legal_name, tax_id, person_id, is_active) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, legalName, taxId, personId, active);
    }

    /** Crea terceros "Prefijo 01", "Prefijo 02"…, cargados en orden mezclado. */
    private void createNumberedThirdParties(String prefix, int count) {
        List<String> shuffled = new ArrayList<>(names(prefix, 1, count));
        Collections.shuffle(shuffled, new java.util.Random(64));
        for (String name : shuffled) {
            createThirdParty(name, null, null, true);
        }
    }

    /** "Prefijo 01" … "Prefijo NN", en orden. */
    private List<String> names(String prefix, int from, int to) {
        List<String> result = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            result.add("%s %02d".formatted(prefix, i));
        }
        return result;
    }

    /** Un gasto a nombre del tercero. Devuelve su id. */
    private long createExpenseFor(long thirdPartyId) {
        Long cashPlan = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type) "
                        + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET') RETURNING id", Long.class);
        Long expensePlan = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type) "
                        + "VALUES ('5.1.1.01.004', 'Ferreteria', 'EXPENSE') RETURNING id", Long.class);
        Long financialAccount = jdbc.queryForObject(
                "INSERT INTO financial_accounts (name, account_type, account_id) "
                        + "VALUES ('Caja sede', 'CASH', ?) RETURNING id", Long.class, cashPlan);
        Long paymentMethod = jdbc.queryForObject(
                "INSERT INTO payment_methods (name) VALUES ('Efectivo') RETURNING id", Long.class);
        return jdbc.queryForObject(
                "INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                        + "payment_method_id, transaction_date, description, total_amount, third_party_id) "
                        + "VALUES ('EXPENSE', ?, ?, ?, DATE '2026-03-05', 'Pintura', 8000, ?) RETURNING id",
                Long.class, expensePlan, financialAccount, paymentMethod, thirdPartyId);
    }

    /** Los terceros de la página, en el orden en que vinieron. */
    private List<String> legalNames(String body) {
        return JsonPath.read(body, "$.items[*].legalName");
    }

    private int total(String body) {
        return ((Number) JsonPath.read(body, "$.total")).intValue();
    }

    /** Busca un tercero por id en la página de la respuesta. */
    private Map<String, Object> findInPage(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$.items[?(@.id == " + id + ")]");
        assertThat(found).as("el tercero %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    private void verifyReportedThirdParty(String body, long id, String legalName) {
        assertThat(((Number) JsonPath.read(body, "$.details.thirdParty.id")).longValue()).isEqualTo(id);
        assertThat((String) JsonPath.read(body, "$.details.thirdParty.legalName")).isEqualTo(legalName);
    }

    private void verifyNoOwnContact(long id) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT email, phone, address FROM third_parties WHERE id = ?", id);
        assertThat(row.get("email")).isNull();
        assertThat(row.get("phone")).isNull();
        assertThat(row.get("address")).isNull();
    }

    private Map<String, Object> personRow(long id) {
        return jdbc.queryForMap(
                "SELECT first_name, last_name, document_number, email, phone, address "
                        + "FROM people WHERE id = ?", id);
    }

    private int thirdPartyCount() {
        return jdbc.queryForObject("SELECT count(*) FROM third_parties", Integer.class);
    }

    private String taxIdInDatabase(long id) {
        return jdbc.queryForObject("SELECT tax_id FROM third_parties WHERE id = ?", String.class, id);
    }

    private Long personIdInDatabase(long id) {
        return jdbc.queryForObject("SELECT person_id FROM third_parties WHERE id = ?", Long.class, id);
    }

    private boolean isActive(long id) {
        return jdbc.queryForObject("SELECT is_active FROM third_parties WHERE id = ?", Boolean.class, id);
    }
}
