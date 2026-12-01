#!/usr/bin/env python3
"""检查、登记或显式启用 XXL-JOB 2.4 的数据填报作业。"""

import argparse
import getpass
import json
import os
import sys
from http.cookiejar import CookieJar
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import HTTPCookieProcessor, build_opener


APP = "dataforge-server"
JOBS = {
    "fillTaskGenerateJob": ("填报周期任务生成", "0 * * * * ?"),
    "fillOutboxRelayJob": ("填报事件投递", "0 * * * * ?"),
    "fillMergeJob": ("填报合并", "0 * * * * ?"),
    "fillOverdueJob": ("填报逾期检查", "0 0/5 * * * ?"),
    "fillRemindJob": ("填报截止提醒", "0 0/30 * * * ?"),
    "fillBpmReconcileJob": ("填报审批对账", "0 0/30 * * * ?"),
    "fillAttachmentCleanupJob": ("填报过期附件清理", "0 0 * * * ?"),
}


class Admin:
    def __init__(self, url, username, password):
        self.url = url.rstrip("/")
        self.session = build_opener(HTTPCookieProcessor(CookieJar()))
        self.post("login", userName=username, password=password)

    def post(self, path, **form):
        with self.session.open(self.url + "/" + path, urlencode(form).encode(), timeout=30) as response:
            try:
                result = json.load(response)
            except (ValueError, UnicodeDecodeError) as exc:
                raise RuntimeError(f"{path} 未返回 JSON，请核对管理端地址和登录状态") from exc
        if "code" in result and result["code"] != 200:
            raise RuntimeError(f"{path} 失败：{result.get('msg')}")
        return result

    def rows(self, path, **form):
        offset = 0
        while True:
            page = self.post(path, start=offset, length=100, **form)
            rows = page["data"]
            yield from rows
            offset += len(rows)
            if not rows or offset >= page["recordsFiltered"]:
                return

    def group(self):
        return next((row for row in self.rows("jobgroup/pageList", appname=APP)
                     if row["appname"] == APP), None)

    def tasks(self, group_id):
        matches = {}
        for task in self.rows("jobinfo/pageList", jobGroup=group_id, triggerStatus=-1):
            name = task["executorHandler"]
            if name in JOBS:
                if name in matches:
                    raise ValueError(f"{name} 存在多个同名任务，请先在任务管理中核对")
                matches[name] = task
        return matches


def run(admin, action, names):
    group = admin.group()
    if not group:
        if action != "install":
            raise ValueError(f"执行器 {APP} 尚未登记")
        admin.post("jobgroup/save", appname=APP, title="数据研发", addressType=0, addressList="")
        group = admin.group()
        if not group:
            raise RuntimeError("执行器创建后仍未查到")
    group_id = group["id"]
    print(f"执行器 {APP}（{group_id}），注册地址 {group.get('addressList') or '暂无'}")
    tasks = admin.tasks(group_id)
    if action == "install":
        for name in names:
            if name not in tasks:
                title, cron = JOBS[name]
                admin.post("jobinfo/add", jobGroup=group_id, jobDesc=title, author="DataForge",
                           alarmEmail="", scheduleType="CRON", scheduleConf=cron, misfireStrategy="DO_NOTHING",
                           executorRouteStrategy="FIRST", executorBlockStrategy="DISCARD_LATER",
                           executorHandler=name, executorParam="", executorTimeout=0, executorFailRetryCount=0,
                           glueType="BEAN", childJobId="")
        tasks = admin.tasks(group_id)
    if action == "enable":
        for name in names:
            if name not in tasks:
                raise ValueError(f"{name} 未登记，请先执行 install")
            if tasks[name]["glueType"] != "BEAN":
                raise ValueError(f"{name} 已有配置使用其他运行模式，请先在管理端核对")
        for name in names:
            if tasks[name]["triggerStatus"] == 0:
                admin.post("jobinfo/start", id=tasks[name]["id"])
        tasks = admin.tasks(group_id)
    for name in names:
        task = tasks.get(name)
        if task:
            status = "已启动" if task["triggerStatus"] == 1 else "已停用"
            print(f"{name}\t{status}\t{task['id']}\t{task['scheduleType']} {task['scheduleConf']}")
        else:
            print(f"{name}\t未登记")
    return all(name in tasks and (action != "enable" or tasks[name]["triggerStatus"] == 1)
               for name in names)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "install", "enable"), nargs="?", default="check")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--handler", choices=JOBS, action="append", help="指定作业，可重复")
    selection.add_argument("--all", action="store_true", help="选择全部七项作业")
    args = parser.parse_args()
    if args.action == "enable" and not (args.handler or args.all):
        parser.error("enable 需要 --handler 或 --all 明确选择要启动的作业")
    url = os.getenv("XXL_ADMIN_URL", "http://127.0.0.1:18989/xxl-job-admin")
    username = os.getenv("XXL_ADMIN_USERNAME", "admin")
    password = os.getenv("XXL_ADMIN_PASSWORD") or getpass.getpass("XXL-JOB 管理员密码：")
    admin = Admin(url, username, password)
    return 0 if run(admin, args.action, tuple(dict.fromkeys(args.handler or JOBS))) else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, RuntimeError, URLError, TimeoutError) as error:
        sys.exit(str(error))
