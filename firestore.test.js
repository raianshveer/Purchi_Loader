const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validCreatePayload(uid, overrides = {}) {
  const nowPast = new Date(Date.now() - 5000);
  return {
    userId: uid,
    name: "Wheat Batch A",
    entryDate: "2026-12-16",
    weight: 42.5,
    weightUnit: "kg",
    rate: 28.0,
    totalAmount: 1190.0,
    photoSource: "camera",
    notes: "Dry grain slip #14",
    localPhotoPath: "/data/user/0/com.aistudio.snapledger.qrmxkp/files/entry_photos/entry_1.jpg",
    photoThumbnailBase64: "dGVzdF90aHVtYm5haWw=",
    createdAt: nowPast,
    updatedAt: nowPast,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot read or write entries", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("entries").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("entries")
      .doc("entry_1")
      .set(validCreatePayload(ALICE_UID))
  );
});

test("Owner can list empty collection and query ordered by entryDate descending", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("entries")
      .orderBy("entryDate", "desc")
      .get()
  );
});

test("Owner can create, read, partially update, and delete valid entry", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("entries")
    .doc("entry_1");

  await assertSucceeds(docRef.set(validCreatePayload(ALICE_UID)));

  // Minimal payload omitting optional fields (notes, localPhotoPath, photoThumbnailBase64)
  const minimalRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("entries")
    .doc("entry_minimal");
  const past = new Date(Date.now() - 5000);
  await assertSucceeds(
    minimalRef.set({
      userId: ALICE_UID,
      name: "Rice Bag",
      entryDate: "2026-12-16",
      weight: 50,
      weightUnit: "kg",
      rate: 45,
      totalAmount: 2250,
      photoSource: "none",
      createdAt: past,
      updatedAt: past,
    })
  );

  // Partial update mirroring LedgerRepository.updateEntry
  await assertSucceeds(
    docRef.update({
      name: "Wheat Batch A (Updated)",
      entryDate: "2026-12-15",
      weight: 45.0,
      weightUnit: "quintal",
      rate: 29.5,
      totalAmount: 1327.5,
      photoSource: "gallery",
      notes: "Updated note",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(docRef.get());
  await assertSucceeds(docRef.delete());
});

test("Rejects @DocumentId id key, ghost fields, and immutable field tampering", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const entries = aliceDb.collection("users").doc(ALICE_UID).collection("entries");

  // @DocumentId `id` field must be rejected
  await assertFails(
    entries.doc("entry_bad_id").set(validCreatePayload(ALICE_UID, { id: "entry_bad_id" }))
  );

  // Ghost field must be rejected
  await assertFails(
    entries.doc("entry_ghost").set(validCreatePayload(ALICE_UID, { isAdmin: true }))
  );

  // Future timestamp must be rejected
  await assertFails(
    entries.doc("entry_future").set(
      validCreatePayload(ALICE_UID, {
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
    )
  );

  // Invalid bounds: zero weight, bad date, bad unit, oversized thumbnail
  await assertFails(
    entries.doc("entry_zero_wt").set(validCreatePayload(ALICE_UID, { weight: 0 }))
  );
  await assertFails(
    entries.doc("entry_bad_date").set(validCreatePayload(ALICE_UID, { entryDate: "16-12-2026" }))
  );
  await assertFails(
    entries.doc("entry_bad_unit").set(validCreatePayload(ALICE_UID, { weightUnit: "stone" }))
  );
  await assertFails(
    entries.doc("entry_big_img").set(
      validCreatePayload(ALICE_UID, { photoThumbnailBase64: "a".repeat(350001) })
    )
  );

  // Create valid doc, then verify immutable fields cannot be modified
  await assertSucceeds(entries.doc("entry_imm").set(validCreatePayload(ALICE_UID)));
  await assertFails(
    entries.doc("entry_imm").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );
  await assertFails(
    entries.doc("entry_imm").update({
      userId: BOB_UID,
      updatedAt: new Date(Date.now() - 100),
    })
  );
});

test("Cross-user isolation: Alice cannot read, list, create, update, or delete Bob's entries", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context
      .firestore()
      .collection("users")
      .doc(BOB_UID)
      .collection("entries")
      .doc("bob_entry")
      .set(validCreatePayload(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobEntries = aliceDb.collection("users").doc(BOB_UID).collection("entries");

  await assertFails(bobEntries.get());
  await assertFails(bobEntries.doc("bob_entry").get());
  await assertFails(bobEntries.doc("alice_in_bob").set(validCreatePayload(ALICE_UID)));
  await assertFails(
    bobEntries.doc("bob_entry").update({
      name: "Hijacked",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(bobEntries.doc("bob_entry").delete());
});
