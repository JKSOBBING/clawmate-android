import { util } from '@kit.ArkTS';
import fs from '@ohos.file.fs';
import { DataManagerStorage } from '../../../datamanager/DataManagerStorage';
import { parseJsonCompat, stringifyJsonCompat } from '../../../utils/JsonCompat';
import { CLASSROOM_UUID, ClassroomAsset, ClassroomAssetKind, ClassroomAssets } from './ClassroomAssets';

interface ClassroomOwnerData { id: string; notes: string; runIds: string[]; createdAt: number; }
interface CourseData extends ClassroomOwnerData { name: string; }
interface LessonData extends ClassroomOwnerData { courseId: string; title: string; meetingId: string; }
export interface ClassroomCourse extends CourseData { assets: ClassroomAsset[]; }
export interface ClassroomLesson extends LessonData { assets: ClassroomAsset[]; }
interface CatalogData { version: number; courses: CourseData[]; lessons: LessonData[]; }

export const CLASSROOM_NOTE_LIMIT: number = 20000;
const MEETING_ID: RegExp = /^[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/;
const RUN_ID: RegExp = /^[a-zA-Z0-9-]{32,36}$/;

function classroomTitle(value: string): string {
  const name = value.trim();
  if (!name || name.length > 48) { throw new Error('请输入 1–48 字的名称'); }
  return name;
}

export class ClassroomCatalog {
  private path: string;
  private storage: DataManagerStorage = new DataManagerStorage();
  private files: ClassroomAssets;

  constructor(filesDir: string) {
    const root = filesDir + '/classroom';
    this.path = root + '/catalog.json';
    this.files = new ClassroomAssets(root);
  }

  listCourses(): ClassroomCourse[] {
    return this.read().courses.map((course: CourseData): ClassroomCourse => this.course(course));
  }

  listLessons(courseId: string): ClassroomLesson[] {
    return this.read().lessons.filter((lesson: LessonData): boolean => lesson.courseId === courseId)
      .map((lesson: LessonData): ClassroomLesson => this.lesson(lesson));
  }

  getCourse(id: string): ClassroomCourse | undefined {
    const course = this.read().courses.find((item: CourseData): boolean => item.id === id);
    return course ? this.course(course) : undefined;
  }

  getLesson(id: string): ClassroomLesson | undefined {
    const lesson = this.read().lessons.find((item: LessonData): boolean => item.id === id);
    return lesson ? this.lesson(lesson) : undefined;
  }

  getLessonByMeeting(meetingId: string): ClassroomLesson | undefined {
    if (!meetingId) { return undefined; }
    const lesson = this.read().lessons.find((item: LessonData): boolean => item.meetingId === meetingId);
    return lesson ? this.lesson(lesson) : undefined;
  }

  linkedMeetingIds(): string[] {
    return this.read().lessons.map((item: LessonData): string => item.meetingId)
      .filter((id: string): boolean => id.length > 0);
  }

  lessonCounts(): Record<string, number> {
    const counts: Record<string, number> = {};
    for (const lesson of this.read().lessons) {
      const key = lesson.courseId || 'unassigned';
      counts[key] = (counts[key] || 0) + 1;
    }
    return counts;
  }

  saveCourse(name: string, id: string = ''): ClassroomCourse {
    const title = classroomTitle(name);
    const catalog = this.read();
    if (catalog.courses.some((course: CourseData): boolean =>
      course.id !== id && course.name.toLowerCase() === title.toLowerCase())) {
      throw new Error('已有同名课程，请直接打开');
    }
    let course: CourseData;
    if (id) {
      const existing = catalog.courses.find((item: CourseData): boolean => item.id === id);
      if (!existing) { throw new Error('该课程已不存在'); }
      existing.name = title;
      course = existing;
    } else {
      course = { id: util.generateRandomUUID(), name: title, notes: '', runIds: [], createdAt: Date.now() };
      catalog.courses.push(course);
    }
    this.write(catalog);
    return this.course(course);
  }

  saveLesson(courseId: string, title: string, id: string = ''): ClassroomLesson {
    const name = classroomTitle(title);
    const catalog = this.read();
    this.requireCourse(catalog, courseId);
    let lesson: LessonData;
    if (id) {
      lesson = this.requireLesson(catalog, id);
      lesson.title = name;
    } else {
      lesson = { id: util.generateRandomUUID(), courseId: courseId, title: name, meetingId: '',
        notes: '', runIds: [], createdAt: Date.now() };
      catalog.lessons.push(lesson);
    }
    this.write(catalog);
    return this.lesson(lesson);
  }

  attachMeeting(lessonId: string, meetingId: string, fallbackTitle: string): ClassroomLesson {
    if (!MEETING_ID.test(meetingId)) { throw new Error('录音编号无效'); }
    const catalog = this.read();
    const linked = catalog.lessons.find((item: LessonData): boolean => item.meetingId === meetingId);
    if (linked) {
      if (!lessonId || linked.id === lessonId) { return this.lesson(linked); }
      throw new Error('此录音已关联其他课时，请移动原课时');
    }
    let lesson: LessonData;
    if (lessonId) {
      lesson = this.requireLesson(catalog, lessonId);
      if (lesson.meetingId) { throw new Error('该课时已有录音'); }
      lesson.meetingId = meetingId;
    } else {
      lesson = { id: util.generateRandomUUID(), courseId: '', title: fallbackTitle.trim().slice(0, 48) || '录音课时',
        meetingId: meetingId, notes: '', runIds: [], createdAt: Date.now() };
      catalog.lessons.push(lesson);
    }
    this.write(catalog);
    return this.lesson(lesson);
  }

  detachRecording(meetingId: string): void {
    if (!MEETING_ID.test(meetingId)) { return; }
    const catalog = this.read();
    const lesson = catalog.lessons.find((item: LessonData): boolean => item.meetingId === meetingId);
    if (!lesson) { return; }
    lesson.meetingId = '';
    this.write(catalog);
  }

  moveLesson(lessonId: string, courseId: string): void {
    const catalog = this.read();
    this.requireCourse(catalog, courseId);
    const lesson = this.requireLesson(catalog, lessonId);
    if (lesson.courseId === courseId) { return; }
    lesson.courseId = courseId;
    this.write(catalog);
  }

  removeCourse(id: string): void {
    const catalog = this.read();
    const course = catalog.courses.find((item: CourseData): boolean => item.id === id);
    if (!course) { return; }
    for (const lesson of catalog.lessons) {
      if (lesson.courseId === id) { lesson.courseId = ''; }
    }
    // Reuse the same owner ID so assets and Codex results stay addressable after removal.
    if (course.notes || course.runIds.length || this.files.list(id).length) {
      const archived: LessonData = { id: id, courseId: '', title: course.name.slice(0, 40) + ' · 课程资料',
        meetingId: '', notes: course.notes, runIds: course.runIds, createdAt: course.createdAt };
      catalog.lessons.push(archived);
    }
    catalog.courses = catalog.courses.filter((item: CourseData): boolean => item.id !== id);
    this.write(catalog);
  }

  saveNotes(ownerId: string, notes: string): void {
    if (notes.length > CLASSROOM_NOTE_LIMIT) { throw new Error('笔记不能超过 20000 字'); }
    const catalog = this.read();
    const owner = this.requireOwner(catalog, ownerId);
    owner.notes = notes;
    this.write(catalog);
  }

  addRun(ownerId: string, runId: string): void {
    if (!RUN_ID.test(runId)) { throw new Error('委托编号无效'); }
    const catalog = this.read();
    const owner = this.requireOwner(catalog, ownerId);
    if (owner.runIds.includes(runId)) { return; }
    owner.runIds = [runId].concat(owner.runIds);
    this.write(catalog);
  }

  async importAsset(ownerId: string, source: string, name: string, kind: ClassroomAssetKind): Promise<ClassroomAsset> {
    const assertLive = (): void => { this.requireOwner(this.read(), ownerId); };
    assertLive();
    return await this.files.add(ownerId, source, name, kind, assertLive);
  }

  removeAsset(ownerId: string, asset: ClassroomAsset): void {
    this.requireOwner(this.read(), ownerId);
    this.files.remove(ownerId, asset);
  }

  assetPath(ownerId: string, asset: ClassroomAsset): string {
    this.requireOwner(this.read(), ownerId);
    return this.files.path(ownerId, asset);
  }

  private course(value: CourseData): ClassroomCourse {
    return { id: value.id, name: value.name, notes: value.notes, runIds: value.runIds,
      createdAt: value.createdAt, assets: this.files.list(value.id) };
  }

  private lesson(value: LessonData): ClassroomLesson {
    return { id: value.id, courseId: value.courseId, title: value.title, meetingId: value.meetingId,
      notes: value.notes, runIds: value.runIds, createdAt: value.createdAt, assets: this.files.list(value.id) };
  }

  private requireCourse(catalog: CatalogData, courseId: string): void {
    if (courseId && !catalog.courses.some((item: CourseData): boolean => item.id === courseId)) {
      throw new Error('该课程已不存在');
    }
  }

  private requireLesson(catalog: CatalogData, id: string): LessonData {
    const value = catalog.lessons.find((item: LessonData): boolean => item.id === id);
    if (!value) { throw new Error('该课时已不存在'); }
    return value;
  }

  private requireOwner(catalog: CatalogData, id: string): ClassroomOwnerData {
    const course = catalog.courses.find((item: CourseData): boolean => item.id === id);
    return course || this.requireLesson(catalog, id);
  }

  private validateOwner(owner: ClassroomOwnerData, ids: Set<string>): boolean {
    if (!owner || typeof owner.id !== 'string' || !CLASSROOM_UUID.test(owner.id) || ids.has(owner.id) ||
      typeof owner.notes !== 'string' || owner.notes.length > CLASSROOM_NOTE_LIMIT ||
      !Number.isSafeInteger(owner.createdAt) || !Array.isArray(owner.runIds) ||
      owner.runIds.some((id: string): boolean => typeof id !== 'string' || !RUN_ID.test(id))) { return false; }
    ids.add(owner.id);
    return true;
  }

  private read(): CatalogData {
    if (!this.storage.exists(this.path)) { return { version: 1, courses: [], lessons: [] }; }
    const raw = this.storage.readText(this.path);
    if (!raw) { throw new Error('课堂目录暂不可读，请重试'); }
    const catalog = parseJsonCompat<CatalogData>(raw);
    const ownerIds = new Set<string>();
    const meetingIds = new Set<string>();
    if (!catalog || catalog.version !== 1 || !Array.isArray(catalog.courses) || !Array.isArray(catalog.lessons)) {
      throw new Error('课堂目录格式不可用，资料已保留');
    }
    for (const course of catalog.courses) {
      if (!this.validateOwner(course, ownerIds) || typeof course.name !== 'string' || !course.name.trim()) {
        throw new Error('课程目录格式不可用，资料已保留');
      }
    }
    const courseIds = new Set<string>(ownerIds);
    for (const lesson of catalog.lessons) {
      if (!this.validateOwner(lesson, ownerIds) || typeof lesson.title !== 'string' || !lesson.title.trim() ||
        typeof lesson.courseId !== 'string' || typeof lesson.meetingId !== 'string' ||
        (lesson.meetingId && (!MEETING_ID.test(lesson.meetingId) || meetingIds.has(lesson.meetingId)))) {
        throw new Error('课时目录格式不可用，资料已保留');
      }
      if (lesson.meetingId) { meetingIds.add(lesson.meetingId); }
      if (lesson.courseId && !courseIds.has(lesson.courseId)) { lesson.courseId = ''; }
    }
    return catalog;
  }

  private write(catalog: CatalogData): void {
    const temporary = this.path + '.tmp';
    try {
      this.storage.writeText(temporary, stringifyJsonCompat(catalog as Object));
      const file = fs.openSync(temporary, fs.OpenMode.READ_WRITE);
      try { fs.fsyncSync(file.fd); } finally { fs.closeSync(file); }
      fs.renameSync(temporary, this.path);
    } catch (error) {
      try { fs.unlinkSync(temporary); } catch (ignored) {}
      throw error as Error;
    }
  }
}
