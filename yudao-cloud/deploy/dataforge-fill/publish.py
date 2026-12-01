#!/usr/bin/env python3
"""通过 BPM 管理接口部署填报流程。设置 DATAHUB_ADMIN_API 和 DATAHUB_ACCESS_TOKEN 后运行。"""

import json
import os
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def api(path, *, params=None, method="GET", body=None):
    url = os.environ["DATAHUB_ADMIN_API"].rstrip("/") + path
    if params:
        url += "?" + urlencode(params)
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    request = Request(url, data=data, method=method, headers={
        "Authorization": "Bearer " + os.environ["DATAHUB_ACCESS_TOKEN"],
        "Content-Type": "application/json",
    })
    with urlopen(request, timeout=30) as response:
        result = json.load(response)
    if result["code"] != 0:
        raise RuntimeError(f"{path} ({result['code']}): {result.get('msg')}")
    return result["data"]


def publish():
    model = json.loads(Path(__file__).with_name("model.json").read_text(encoding="utf-8"))
    key = model["key"]

    def active():
        return api("/bpm/process-definition/get", params={"key": key})

    current = active()
    if current and current["suspensionState"] == 1:
        return current["id"]
    existing = next((row for row in api("/bpm/model/list") if row["key"] == key), None)
    if existing:
        saved = api("/bpm/model/export", params={"id": existing["id"]})
        # 现有草稿可能由业务管理员修改；不同的审批设置必须由管理员审阅后部署。
        def contains(actual, expected):
            if isinstance(expected, dict):
                return isinstance(actual, dict) and all(
                    contains(actual.get(k), v) for k, v in expected.items())
            if isinstance(expected, list):
                return isinstance(actual, list) and len(actual) == len(expected) and all(
                    contains(a, e) for a, e in zip(actual, expected))
            return actual == expected

        if not contains(saved, model):
            raise ValueError("现有填报模型与基线不同，请在流程模型中核对后部署")
        model_id = existing["id"]
    else:
        if not any(c["code"] == model["category"] for c in api("/bpm/category/simple-list")):
            api("/bpm/category/create", method="POST", body={
                "name": "数据研发", "code": model["category"], "sort": 20, "status": 0,
            })
        model["managerUserIds"] = [api("/system/auth/get-permission-info")["user"]["id"]]
        model_id = api("/bpm/model/create", method="POST", body=model)
    api("/bpm/model/deploy", method="POST", params={"id": model_id})
    definition = active()
    if not definition or definition["suspensionState"] != 1:
        raise RuntimeError("填报流程发布后未发现生效的流程定义")
    return definition["id"]


if __name__ == "__main__":
    print(publish())
