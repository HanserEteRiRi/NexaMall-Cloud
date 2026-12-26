"""Run after a full clean verify. Compare test identities including parameter indices."""
import re
from pathlib import Path
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[1]
expected = set((root / "scripts/m5-tests.txt").read_text(encoding="utf-8").splitlines())
if len(expected) != 62:
    raise SystemExit("Expected 62 distinct M5 cases")
prior = {
    "com.nexamall.trade." + case for case in (
        "ModuleBoundaryIT#inspectAllSixProductionOutputsBeforeBootRepackagingLayout",
        "ModuleBoundaryIT#tradeMayUseInventoryContractButNotImplementation",
        "RecoveryIT#expiredClaimCannotOverwriteTheWorkerThatResumedTheSameReservations",
        "RuntimeModeIT#conflictingRolesFailBeforeOpeningDatabaseOrListener",
        "RuntimeModeIT#headlessResolverAndRoundRobinAreOnTheRuntimeClasspath",
        "RuntimeModeIT#packagedApiResolvesTheHeadlessTargetAndReusesItsChannel(Path)",
        "RuntimeModeIT#separateApiAndWorkerKeepBuyerScopeAndDrainOnTerm",
    )
}
prior.update('com.nexamall.identity.' + case for case in (
    "AccountsIT#competingRegistrationsHaveOneWinner",
    "AccountsIT#oneAddressThreeIndependentDomainsWithNoClientSelectedRights",
    "CredentialsIT#buyerResetLeavesMerchantAndPendingPlatformUnchanged",
    "CredentialsIT#disabledCannotResetEvenWithAnUnexpiredCredential",
    "EmailTest#aliasesAreDistinctAndMalformedInputsAreRejected",
    "IdentityIT#packagedServiceUsesIsolatedRuntimeRoleAndCorrelatesErrors",
    "IdentityRaceIT#auditFailureRollsBackThenCommittedResetSurvivesLostResponseAndRestart",
    "IdentityRaceIT#rolledBackRegistrationNeverHandsOffMailOrLeaksAnException",
    "IdentityRaceIT#twoProcessesQueueRegistrationActivationAndResendOnTheSameAccount",
    "PasswordPolicyTest#adaptiveEncodingUsesIndependentSalts",
    "VerificationIT#attemptsAndExpiryPersistButWrongDomainAndPurposeNeverChangeThem",
    "VerificationIT#retryAfterDeliveryFailureResendAndLateMail",
))
sensitive = re.compile(
    r"example\.invalid|redaction-probe|isolated audit failure|[a-f0-9-]{36}\.[a-z0-9_-]{43}"
    r"|\{pbkdf2-sha256-600000\}|eyJ[\w-]+\.[\w-]+\.[\w-]+|NM_(BUYER|MERCHANT|PLATFORM)="
    r"|[?&](code|code_verifier|otp|password)=|BEGIN (RSA )?PRIVATE KEY", re.I)
actual = set()
for report in root.glob("*/target/*-reports/TEST-*.xml"):
    tree = ElementTree.parse(report)
    if report.relative_to(root).parts[0] in ("identity-service", "gateway-service", "merchant-service"):
        for node in tree.iter():
            if node.tag in {"system-out", "system-err", "failure", "error"} and sensitive.search(
                    "".join(node.itertext()) + node.get("message", "")):
                raise SystemExit("Sensitive marker in identity, gateway or merchant test output")
    for case in tree.iter("testcase"):
        identity = case.attrib["classname"] + "#" + case.attrib["name"]
        if identity in actual or any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
            raise SystemExit("Repeated or unsuccessful case: " + identity)
        actual.add(identity)
missing = (expected | prior) - actual
if missing:
    raise SystemExit("Missing baseline cases: " + ", ".join(sorted(missing)))
baseline = set((root / "scripts/m7-b-tests.txt").read_text(encoding="utf-8").splitlines())
edge = set((root / "scripts/m7-c-tests.txt").read_text(encoding="utf-8").splitlines())
if len(baseline) != 99 or len(edge) != 24 or baseline & edge:
    raise SystemExit("Unexpected M7 test inventory")
merchant = set((root / "scripts/m7-d-tests.txt").read_text(encoding="utf-8").splitlines())
if len(merchant) != 18 or merchant & (baseline | edge):
    raise SystemExit("Unexpected merchant test inventory")
staff = set((root / "scripts/m7-e-tests.txt").read_text(encoding="utf-8").splitlines())
previous = baseline | edge | merchant
if len(staff) != 16 or staff & previous:
    raise SystemExit("Unexpected staff test inventory")
previous |= staff
web = set((root / "scripts/m7-f1-tests.txt").read_text(encoding="utf-8").splitlines())
if len(web) != 6 or web & previous:
    raise SystemExit("Unexpected web identity test inventory")
business = set((root / "scripts/m7-f2-tests.txt").read_text(encoding="utf-8").splitlines())
if len(business) != 6 or business & (previous | web):
    raise SystemExit("Unexpected business test inventory")
package = set((root / "scripts/m7-f3a-tests.txt").read_text(encoding="utf-8").splitlines())
accepted = previous | web | business
if len(package) != 6 or package & accepted:
    raise SystemExit("Unexpected package test inventory")
missing = (accepted | package) - actual
if missing:
    raise SystemExit("Missing M7 cases: " + ", ".join(sorted(missing)))
print(f"M7-F1 prior {len(previous)}, new {len(web)}, total {len(previous | web)}, skipped 0, output markers 0")
print(f"M7-F2 prior {len(previous | web)}, new {len(business)}, total {len(accepted)}, skipped 0, output markers 0")
if actual != accepted | package:
    raise SystemExit("Unregistered package test")
print(f"M7-F3a prior {len(accepted)}, new {len(package)}, total {len(actual)}, skipped 0, output markers 0")
print(f"M5 baseline {len(expected)}/{len(expected)}, additional tests {len(actual - expected)}")
for name in sorted(actual - expected):
    print("+", name)
