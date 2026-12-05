const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_vidcraft_123";
const BOB_UID = "bob_vidcraft_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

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

function validQuotaPayload(uid, overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    displayName: "Irfan",
    dailyCreditLimit: 2,
    creditsUsedToday: 0,
    lastResetDate: "2026-12-05",
    totalVideosGenerated: 0,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function validVideoJobPayload(uid, overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    mode: "TEXT_TO_VIDEO",
    originalPrompt: "A glowing lantern floating over snow-capped Himalayan valleys at dusk",
    promptLanguage: "EN",
    style: "CINEMATIC",
    durationSeconds: 30,
    resolution: "HD_1080P",
    status: "QUEUED",
    progressPercent: 0,
    currentSegment: 0,
    totalSegments: 4,
    statusMessage: "Queued for generation",
    creditsCharged: 1,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

test("Unauthenticated users cannot read or write profiles or videoJobs", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set(validQuotaPayload(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("videoJobs").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("videoJobs")
      .doc("job_1")
      .set(validVideoJobPayload(ALICE_UID))
  );
});

test("Owner can create and update user quota profile, but cannot inflate dailyCreditLimit", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const userRef = aliceDb.collection("users").doc(ALICE_UID);

  await assertSucceeds(userRef.set(validQuotaPayload(ALICE_UID)));
  await assertSucceeds(userRef.get());

  await assertSucceeds(
    userRef.update({
      creditsUsedToday: 1,
      totalVideosGenerated: 1,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Tampering with dailyCreditLimit must fail
  await assertFails(
    userRef.update({
      dailyCreditLimit: 99,
      updatedAt: new Date(Date.now() - 300),
    })
  );

  // Exceeding dailyCreditLimit must fail
  await assertFails(
    userRef.update({
      creditsUsedToday: 3,
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Future timestamp must fail
  await assertFails(
    userRef.update({
      creditsUsedToday: 2,
      updatedAt: new Date(Date.now() + 60000),
    })
  );
});

test("Owner can create, list, update progress, retry failed job, and terminal-lock completed job", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const jobsCol = aliceDb.collection("users").doc(ALICE_UID).collection("videoJobs");

  // Empty collection list succeeds
  await assertSucceeds(jobsCol.get());

  const jobRef = jobsCol.doc("job_101");
  await assertSucceeds(jobRef.set(validVideoJobPayload(ALICE_UID)));

  // Reject @DocumentId 'id' leakage
  await assertFails(
    jobsCol.doc("job_102").set(validVideoJobPayload(ALICE_UID, { id: "job_102" }))
  );

  // Progress update to FAILED succeeds
  await assertSucceeds(
    jobRef.update({
      status: "FAILED",
      progressPercent: 25,
      currentSegment: 1,
      statusMessage: "Network timeout",
      errorMessage: "Timed out polling queue.fal.run",
      updatedAt: new Date(Date.now() - 400),
    })
  );

  // Retrying FAILED job back to QUEUED succeeds
  await assertSucceeds(
    jobRef.update({
      status: "QUEUED",
      progressPercent: 0,
      currentSegment: 0,
      statusMessage: "Retrying job",
      updatedAt: new Date(Date.now() - 300),
    })
  );

  // Mark COMPLETED
  await assertSucceeds(
    jobRef.update({
      status: "COMPLETED",
      progressPercent: 100,
      currentSegment: 4,
      statusMessage: "Ready to preview",
      remoteVideoUrl: "https://v3b.fal.media/files/sample/output.mp4",
      localFileName: "vidcraft_job_101.mp4",
      estimatedSecondsLeft: 0,
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Terminal state lock: cannot update COMPLETED job
  await assertFails(
    jobRef.update({
      statusMessage: "Tampered",
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Owner can delete from history
  await assertSucceeds(jobRef.delete());
});

test("Cross-user isolation: Bob cannot read or modify Alice profile or videoJobs", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(ALICE_UID).set(validQuotaPayload(ALICE_UID));
    await db
      .collection("users")
      .doc(ALICE_UID)
      .collection("videoJobs")
      .doc("job_alice")
      .set(validVideoJobPayload(ALICE_UID));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("videoJobs")
      .get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("videoJobs")
      .doc("job_alice")
      .update({ status: "FAILED" })
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("videoJobs")
      .doc("job_alice")
      .delete()
  );
});
