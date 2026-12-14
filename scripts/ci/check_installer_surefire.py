"""Require positive Surefire evidence for the two PostgreSQL boots in task 18."""

from pathlib import Path
import xml.etree.ElementTree as ET


SUITE = "it.comune.trieste.ouf.onboarding.OnboardingEmptyStartTest"
METHOD = "emptySchemaThenRestartWithApplicationRoleAndMovedGateways"
REPORT = Path("target/surefire-reports") / f"TEST-{SUITE}.xml"


def check(report):
    suite = ET.parse(report).getroot()
    if suite.tag != "testsuite" or suite.get("name") != SUITE:
        raise ValueError("Unexpected installer test suite")
    cases = suite.findall("testcase")
    if suite.get("tests") != str(len(cases)):
        raise ValueError("Inconsistent Surefire test count")
    for counter, tag in (("skipped", "skipped"), ("failures", "failure"), ("errors", "error")):
        if suite.get(counter) != "0" or suite.find(f".//{tag}") is not None:
            raise ValueError(f"Installer suite must have zero {counter}")

    # JUnit can include the injected CapturedOutput parameter in the method name.
    names = {METHOD, f"{METHOD}(CapturedOutput)",
             f"{METHOD}(org.springframework.boot.test.system.CapturedOutput)"}
    matches = [case for case in cases if case.get("classname") == SUITE and case.get("name") in names]
    if len(matches) != 1:
        raise ValueError(f"Expected exactly one {METHOD}, found {len(matches)}")
    return len(cases)


if __name__ == "__main__":
    try:
        count = check(REPORT)
    except (OSError, ET.ParseError, ValueError) as error:
        raise SystemExit(f"Installer qualification failed for {REPORT}: {error}")
    print(f"PET-onboarding-016: {SUITE}#{METHOD} passed. Tests: {count}, skipped: 0, failures: 0, errors: 0")
