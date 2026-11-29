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

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function notesCol(db, uid) {
  return db.collection("users").doc(uid).collection("notes");
}

function validNotePayload(uid, overrides = {}) {
  const past = new Date(Date.now() - 10000);
  return {
    userId: uid,
    localId: 1,
    title: "Shopping List",
    content: "Milk, eggs, bread",
    pinned: false,
    localUpdatedAt: Date.now() - 5000,
    createdAt: past,
    updatedAt: past,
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

test("Unauthenticated user: cannot read, list, create, update, or delete notes", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(notesCol(unauthDb, ALICE_UID).get());
  await assertFails(notesCol(unauthDb, ALICE_UID).doc("note_1").get());
  await assertFails(
    notesCol(unauthDb, ALICE_UID).doc("note_1").set(validNotePayload(ALICE_UID))
  );
  await assertFails(notesCol(unauthDb, ALICE_UID).doc("note_1").delete());
});

test("Authenticated owner: valid Kotlin create, list, get, partial update, and delete succeed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = notesCol(aliceDb, ALICE_UID);

  // Empty list query matches Kotlin sync/listener query
  await assertSucceeds(col.get());

  await assertSucceeds(col.doc("note_1").set(validNotePayload(ALICE_UID)));
  await assertSucceeds(col.doc("note_1").get());
  await assertSucceeds(col.get());

  // Partial update mirroring NotesCloudRepository.upsertNote / updatePin
  await assertSucceeds(
    col.doc("note_1").update({
      title: "Updated List",
      content: "Milk, eggs, bread, coffee",
      pinned: true,
      localUpdatedAt: Date.now() - 1000,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Pin-only update
  await assertSucceeds(
    col.doc("note_1").update({
      pinned: false,
      localUpdatedAt: Date.now() - 500,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  await assertSucceeds(col.doc("note_1").delete());
});

test("Shadow ghost fields, @DocumentId id field, and invalid IDs are rejected", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = notesCol(aliceDb, ALICE_UID);

  // Reject ghost field on create
  await assertFails(
    col.doc("note_ghost").set(validNotePayload(ALICE_UID, { isVerified: true }))
  );

  // Reject @DocumentId 'id' inside written fields
  await assertFails(
    col.doc("note_with_id").set(validNotePayload(ALICE_UID, { id: "note_with_id" }))
  );

  // Reject invalid noteId characters
  await assertFails(
    col.doc("bad note$id!").set(validNotePayload(ALICE_UID))
  );

  // Create valid doc then test shadow update rejection
  await assertSucceeds(col.doc("note_2").set(validNotePayload(ALICE_UID)));
  await assertFails(
    col.doc("note_2").update({
      title: "Modified",
      ghostField: "hack",
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("Immutable fields (userId, createdAt), future timestamps, and size bounds are enforced", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = notesCol(aliceDb, ALICE_UID);

  // Reject oversized title (> 200)
  await assertFails(
    col.doc("note_big_title").set(validNotePayload(ALICE_UID, { title: "a".repeat(201) }))
  );

  // Reject oversized content (> 20000)
  await assertFails(
    col.doc("note_big_body").set(validNotePayload(ALICE_UID, { content: "b".repeat(20001) }))
  );

  // Reject future timestamp (> request.time)
  await assertFails(
    col.doc("note_future").set(
      validNotePayload(ALICE_UID, {
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
    )
  );

  // Reject userId spoofing on create
  await assertFails(
    col.doc("note_spoof").set(validNotePayload(BOB_UID))
  );

  await assertSucceeds(col.doc("note_3").set(validNotePayload(ALICE_UID)));

  // Reject changing createdAt
  await assertFails(
    col.doc("note_3").update({
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject changing userId
  await assertFails(
    col.doc("note_3").update({
      userId: BOB_UID,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Cross-user isolation: Alice cannot read, list, write, or delete Bob's notes", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await notesCol(context.firestore(), BOB_UID)
      .doc("bob_note_1")
      .set(validNotePayload(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobColAsAlice = notesCol(aliceDb, BOB_UID);

  await assertFails(bobColAsAlice.get());
  await assertFails(bobColAsAlice.doc("bob_note_1").get());
  await assertFails(bobColAsAlice.doc("bob_note_2").set(validNotePayload(ALICE_UID)));
  await assertFails(
    bobColAsAlice.doc("bob_note_1").update({
      title: "Hijacked",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(bobColAsAlice.doc("bob_note_1").delete());
});
