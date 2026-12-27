import unittest
from unittest.mock import patch
from fastapi.testclient import TestClient
from main import app

client=TestClient(app)
class AdvisorTests(unittest.TestCase):
    @patch.dict("os.environ",{"FLOWFORGE_LLM_ENDPOINT":"","FLOWFORGE_LLM_KEY":"","FLOWFORGE_LLM_MODEL":""})
    def test_dispatch_diagnosis(self):
        r=client.post("/analyze",json={"status":"dead_lettered","attempts":0,"max_attempts":3,"error":"outbox"})
        self.assertEqual(r.status_code,200)
        self.assertEqual(r.json()["category"],"dispatch")
        self.assertEqual(r.json()["method"],"rules")
    def test_invalid_counts(self):
        self.assertEqual(client.post("/analyze",json={"status":"running","attempts":4,"max_attempts":3}).status_code,422)
    def test_anomaly(self):
        self.assertTrue(client.post("/anomalies",json={"durations_ms":[10,11,10,11,9,10,12,10],"candidate_ms":100}).json()["anomaly"])
        self.assertFalse(client.post("/anomalies",json={"durations_ms":[10,11,10,11,9,10,12,10],"candidate_ms":11}).json()["anomaly"])
    def test_draft(self):
        d=client.post("/draft-workflow",json={"name":"Example","instruction":"trim then uppercase","text":" a "}).json()
        self.assertTrue(d["requires_review"])
        self.assertEqual(d["definition"]["steps"][1]["payload"]["text"],"a")
        self.assertEqual(d["definition"]["steps"][1]["dependsOn"],["step_1"])
    def test_isolation_forest(self):
        try:
            import sklearn
        except ImportError:
            self.skipTest("Optional scikit-learn not installed")
        r=client.post("/ml/anomalies",json={"durations_ms":[10+i%5 for i in range(50)],"candidate_ms":1000})
        self.assertEqual(r.status_code,200)
        self.assertEqual(r.json()["method"],"isolation_forest_with_mad")
        self.assertTrue(r.json()["anomaly"])
    def test_unknown_actions(self):
        self.assertEqual(client.post("/draft-workflow",json={"name":"Example","instruction":"run arbitrary code"}).status_code,422)
if __name__ == "__main__":
    unittest.main()
