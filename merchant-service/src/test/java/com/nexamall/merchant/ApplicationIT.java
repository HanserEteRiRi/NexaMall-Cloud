package com.nexamall.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class ApplicationIT {
    private static final String MATERIALS = "/api/merchant/materials";
    private static final String APPLICATIONS = "/api/merchant/applications";
    private static final String REVIEW = "/api/platform/applications/";
    private static final String PROOF = "/api/platform/materials/";

    private static void denied(int expected, Executable action) {
        assertThat(assertThrows(Rejected.class, action).status).isEqualTo(expected);
    }

    @Test
    void restrictsMaterialTypeSizeCountAndVisibility() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            for (String invalid : List.of("https://example.invalid", "../file", "SYNTHETIC-", "SYNTHETIC-" + "a".repeat(4087))) {
                denied(400, () -> lab.call(owner, MATERIALS, "upload", Map.of("type", "text/plain", "content", invalid)));
            }
            denied(400, () -> lab.call(owner, MATERIALS, "upload", Map.of("type", "image/jpeg", "content", "SYNTHETIC-proof")));
            lab.call(owner, MATERIALS, "limit", Map.of("type", "text/plain", "content", "SYNTHETIC-" + "a".repeat(4086)));
            String id = lab.upload(owner, "upload");
            for (int i = 2; i < 16; i++) lab.upload(owner, "upload" + i);
            denied(409, () -> lab.upload(owner, "overflow"));
            assertThat(lab.upload(owner, "upload")).isEqualTo(id);
            assertThat(lab.db.queryForObject("SELECT count(*) FROM merchant.material", Integer.class)).isEqualTo(16);
            String path = MATERIALS + "/" + id;
            assertThat(lab.call(owner, path, "", null)).contains("SYNTHETIC-proof");
            denied(404, () -> lab.call(lab.other, path, "", null));
            denied(404, () -> lab.call(lab.reviewer, PROOF + id, "", null));
            lab.apply(owner, "apply", "Example A", id, "DIGITAL");
            assertThat(lab.call(lab.reviewer, PROOF + id, "", null)).contains("SYNTHETIC-proof");
            denied(403, () -> lab.call(BusinessLab.actor("PLATFORM"), PROOF + id, "", null));
        }
    }

    @Test
    void validatesAllReferencesBeforeCreatingAnApplication() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            String first = lab.upload(owner, "one");
            String second = lab.upload(owner, "two");
            String third = lab.upload(owner, "three");
            String fourth = lab.upload(owner, "four");
            String foreign = lab.upload(lab.other, "one");
            for (var proofs : List.of(List.of(), List.of(first, first), List.of(first, second, third, fourth))) {
                denied(400, () -> lab.call(owner, APPLICATIONS, "submit", Map.of("legalName", "Example A",
                        "contact", "Test Contact", "categories", List.of("FOOD"), "materials", proofs)));
            }
            for (var categories : List.of(List.of(), List.of("FOOD", "FOOD"), List.of("DIGITAL", "UNKNOWN"))) {
                denied(400, () -> lab.call(owner, APPLICATIONS, "submit", Map.of("legalName", "Example A",
                        "contact", "Test Contact", "categories", categories, "materials", List.of(first))));
            }
            denied(400, () -> lab.call(owner, APPLICATIONS, "submit", Map.of("legalName", "Example A",
                    "contact", "Test Contact", "categories", List.of("FOOD"), "materials", List.of(first),
                    "applicant", lab.other.id())));
            denied(404, () -> lab.apply(owner, "submit", "Example A", foreign, "FOOD"));
            denied(404, () -> lab.apply(owner, "submit", "Example A", UUID.randomUUID().toString(), "FOOD"));
            assertThat(lab.db.queryForList("SELECT id FROM merchant.application")).isEmpty();
            var reply = lab.call(owner, APPLICATIONS, "submit", Map.of("legalName", "Example A",
                    "contact", "Test Contact", "categories", List.of("FOOD", "DIGITAL"),
                    "materials", List.of(first, second, third)));
            var id = MerchantService.JSON.readValue(reply, Map.class).get("id");
            assertThat(lab.call(owner, APPLICATIONS, "submit", Map.of("legalName", "Example A",
                    "contact", "Test Contact", "categories", List.of("DIGITAL", "FOOD"),
                    "materials", List.of(third, first, second)))).isEqualTo(reply);
            assertThat(lab.call(owner, APPLICATIONS + "/" + id, "", null))
                    .contains(first, second, third, "FOOD", "DIGITAL").doesNotContain(fourth);
        }
    }

    @Test
    void scopesReplayAndHistoryByApplicantAndPreservesRejectedSnapshot() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            var other = lab.other;
            String proof = lab.upload(owner, "same");
            String first = lab.apply(owner, "same", "Example A", proof, "DIGITAL");
            assertThat(lab.apply(owner, "same", "Example A", proof, "DIGITAL")).isEqualTo(first);
            denied(409, () -> lab.apply(owner, "same", "Example A", proof, "FOOD"));
            denied(409, () -> lab.apply(owner, "another", "Example A", proof, "DIGITAL"));
            String unrelated = lab.apply(other, "same", "Example B", lab.upload(other, "same"), "FOOD");
            assertThat(unrelated).isNotEqualTo(first);
            String path = APPLICATIONS + "/" + first;
            denied(404, () -> lab.call(other, path, "", null));
            denied(403, () -> lab.call(BusinessLab.actor("PLATFORM"), REVIEW + first, "", null));
            assertThat(lab.call(lab.reviewer, REVIEW + first, "", null)).contains(first, proof);
            assertThat(lab.db.queryForList("SELECT id FROM merchant.business")).isEmpty();
            // Isolate versioning from review commands by changing only the review outcome as migration owner.
            assertThat(lab.db.update("""
                    UPDATE merchant.application SET status='REJECTED',reason='Revise documents'
                    WHERE id=? AND applicant=? AND version=1 AND status='PENDING'
                    """, UUID.fromString(first), owner.subject())).isOne();
            String frozen = lab.call(owner, path, "", null);
            assertThat(frozen).contains("Revise documents", "Example A", "Test Contact", "DIGITAL", proof);
            String revised = lab.upload(owner, "revised");
            String second = lab.apply(owner, "again", "Example Revised", revised, "FOOD");
            assertThat(second).isNotEqualTo(first);
            assertThat(lab.apply(owner, "same", "Example A", proof, "DIGITAL")).isEqualTo(first);
            assertThat(lab.call(owner, path, "", null)).isEqualTo(frozen);
            assertThat(lab.call(owner, APPLICATIONS + "/" + second, "", null))
                    .contains(revised, "FOOD", "Example Revised").doesNotContain(proof, "Revise documents");
            assertThat(lab.call(owner, APPLICATIONS + "/page/0", "", null))
                    .contains(first, second).doesNotContain(unrelated);
            assertThat(lab.call(lab.reviewer, REVIEW + "page/0", "", null))
                    .contains(second, unrelated).doesNotContain(first);
            assertThat(lab.db.queryForList("""
                    SELECT version FROM merchant.application WHERE applicant=? ORDER BY version
                    """, Integer.class, owner.subject())).containsExactly(1, 2);
            assertThat(lab.db.queryForList("SELECT subject FROM merchant.proprietor")).isEmpty();
            lab.db.update("""
                    INSERT INTO merchant.application(id,applicant,version,purpose,legal_name,contact)
                    SELECT gen_random_uuid(),gen_random_uuid(),1,'ONBOARD','Example ' || i,'Test Contact'
                    FROM generate_series(1,19) AS i
                    """);
            var page = lab.call(lab.reviewer, REVIEW + "page/0", "", null);
            assertThat(MerchantService.JSON.readTree(page).size()).isEqualTo(20);
            var next = lab.call(lab.reviewer, REVIEW + "page/1", "", null);
            assertThat(MerchantService.JSON.readTree(next).size()).isOne();
            assertThat(page.contains(unrelated)).isNotEqualTo(next.contains(unrelated));
        }
    }
}
