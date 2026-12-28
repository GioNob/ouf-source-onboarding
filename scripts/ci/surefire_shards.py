"""Print one comma-separated Maven -Dtest selector for this module."""
import argparse
from pathlib import Path


PACKAGE = "it.comune.trieste.ouf.onboarding."

# Measured suite times (seconds). Keep the two outliers on dedicated runners.
SEEDS = (
    ("application.RowCsvPersistenceTest",),  # 1274
    ("application.RowPeriodicRecheckTest",),  # 561
    ("application.RowPeriodicOwnersTest",),  # 135
    ("application.RowDeliveryTest", "SourceApiRuntimeTest", "ManagedOnboardingReviewRuntimeTest",
     "application.RowCsvLargeFileTest"),  # 137
)


def shards(root):
    classes = sorted(
        ".".join(path.relative_to(root).with_suffix("").parts)
        for path in root.rglob("*.java")
        if "$" not in path.name and (
            path.stem.startswith("Test") or path.stem.endswith(("Test", "Tests", "TestCase"))
        )
    )
    parts = [[PACKAGE + name for name in seed if PACKAGE + name in classes] for seed in SEEDS]
    assigned = {name for part in parts for name in part}
    # Reserve dedicated runners only while their slow class still exists.
    shared = [part for i, part in enumerate(parts) if i >= 2 or not part]
    for name in classes:
        if name not in assigned:
            min(shared, key=len).append(name)
    assigned = [name for part in parts for name in part]
    if len(parts) != 4 or not all(parts) or sorted(assigned) != classes or len(set(assigned)) != len(classes):
        raise ValueError("Expected four nonempty shards covering each test class exactly once")
    return parts


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("part", type=int, choices=range(1, 5))
    args = parser.parse_args()
    print(",".join(shards(Path("src/test/java"))[args.part - 1]))
