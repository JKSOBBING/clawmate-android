"""Tasks HTTP routes using explicit application services."""

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from ..persistence import tasks as task_store
from ..recording_summaries import save_cloud
from .common import guard
from .schemas import MeetingId, ProcessRequest


class CloudSummary(BaseModel):
    base_revision: int = Field(ge=0)
    source_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    text: str = Field(min_length=1, max_length=40000)
    expected_text: str = Field(max_length=200000)
    expected_source: str = Field(max_length=16)


def router(services):
    router = APIRouter(prefix="/api/v1", tags=["tasks"])

    @router.post("/meetings/{mid}/summary", status_code=202)
    async def summarize(mid: str):
        return await services.summarize(mid)

    @router.put("/meetings/{mid}/summary")
    async def save_cloud_summary(mid: MeetingId, body: CloudSummary):
        if mid in services.active:
            raise HTTPException(409, "录音或整理任务仍在运行")
        guard(lambda: save_cloud(mid, body.base_revision, body.source_hash, body.text,
                                 body.expected_text, body.expected_source))
        return services.meeting(mid)

    @router.get("/tasks")
    def tasks(meeting_id: str | None = None):
        return task_store.tasks(meeting_id)

    @router.get("/tasks/{tid}")
    def task(tid: str):
        return guard(lambda: task_store.task(tid))

    @router.post("/tasks/{tid}/cancel", status_code=202)
    def cancel(tid: str):
        return guard(lambda: task_store.cancel(tid))

    @router.post("/tasks/{tid}/retry", status_code=202)
    async def retry(tid: str):
        task = guard(lambda: task_store.task(tid))
        if task["status"] not in ("failed", "cancelled", "interrupted"):
            raise HTTPException(409, "只有失败、取消或中断的任务可重试")
        if task["kind"] == "refine":
            args = task["args"]
            return await services.reprocess(task["mid"], ProcessRequest(**args))
        return await services.summarize(task["mid"])

    return router
