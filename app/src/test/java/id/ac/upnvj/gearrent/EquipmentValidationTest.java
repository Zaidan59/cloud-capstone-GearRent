package id.ac.upnvj.gearrent;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class EquipmentValidationTest {

    @Test
    void updateEquipmentRejectsInvalidStatusAndAcceptsValidStatus() {
        long unitId = given()
            .contentType(ContentType.JSON)
            .header("X-Tenant-Id", "tenant-a")
            .header("X-User-Role", "operator")
            .body(Map.of(
                "assetCode", "VAL-CAM-1",
                "name", "Validation Camera",
                "category", "Camera",
                "dailyRate", 400000.0
            ))
            .when().post("/api/equipments")
            .then().statusCode(201)
            .extract().jsonPath().getLong("id");

        given()
            .contentType(ContentType.JSON)
            .header("X-Tenant-Id", "tenant-a")
            .header("X-User-Role", "operator")
            .body(Map.of("status", "BROKEN"))
            .when().put("/api/equipments/{id}", unitId)
            .then()
            .statusCode(400)
            .body("error", containsString("Unsupported status"));

        given()
            .contentType(ContentType.JSON)
            .header("X-Tenant-Id", "tenant-a")
            .header("X-User-Role", "operator")
            .body(Map.of("status", "available"))
            .when().put("/api/equipments/{id}", unitId)
            .then()
            .statusCode(200)
            .body("status", equalTo("AVAILABLE"));
    }
}
