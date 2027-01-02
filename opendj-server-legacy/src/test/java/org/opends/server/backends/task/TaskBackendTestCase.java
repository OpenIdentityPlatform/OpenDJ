/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2008-2010 Sun Microsystems, Inc.
 * Portions Copyright 2014-2016 ForgeRock AS.
 * Portions Copyright 2026-2027 3A Systems, LLC.
 */
package org.opends.server.backends.task;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.ClientConnection;
import org.opends.server.backends.BackendTestCase;
import org.opends.server.core.AddOperation;
import org.opends.server.core.DirectoryServer;
import org.opends.server.tasks.AddSchemaFileTask;
import org.opends.server.tasks.BackupTask;
import org.opends.server.tasks.DisconnectClientTask;
import org.opends.server.tasks.DummyTask;
import org.opends.server.tasks.EnterLockdownModeTask;
import org.opends.server.tasks.ExportTask;
import org.opends.server.tasks.ImportTask;
import org.opends.server.tasks.InitializeTargetTask;
import org.opends.server.tasks.InitializeTask;
import org.opends.server.tasks.LeaveLockdownModeTask;
import org.opends.server.tasks.PurgeConflictsHistoricalTask;
import org.opends.server.tasks.RebuildTask;
import org.opends.server.tasks.ResetChangeNumberTask;
import org.opends.server.tasks.RestoreTask;
import org.opends.server.tasks.SetGenerationIdTask;
import org.opends.server.tasks.ShutdownTask;
import org.opends.server.tasks.TasksTestCase;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Entry;
import org.opends.server.types.Privilege;
import org.forgerock.opendj.ldap.DN;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.mockito.Mockito.*;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.config.ConfigConstants.ATTR_TASK_INITIALIZE_DOMAIN_DN;
import static org.opends.server.util.ServerConstants.*;
import static org.testng.Assert.*;

/** A set of test cases that can be used to test the task backend. */
public class TaskBackendTestCase
       extends BackendTestCase
{
  @DataProvider
  public Object[][] replicationTaskSubmissionPrivileges()
  {
    return new Object[][] {
        { false, null, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { true, null, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { false, Privilege.DATA_SYNC, ResultCode.INVALID_DN_SYNTAX },
        { true, Privilege.DATA_SYNC, ResultCode.INVALID_DN_SYNTAX },
        { false, Privilege.CONFIG_WRITE, ResultCode.INVALID_DN_SYNTAX },
        { true, Privilege.CONFIG_WRITE, ResultCode.INVALID_DN_SYNTAX }
    };
  }

  @Test(dataProvider = "replicationTaskSubmissionPrivileges")
  public void checkReplicationTaskPrivilegesBeforeDomainValidation(boolean recurring, Privilege privilege,
      ResultCode expected) throws Exception
  {
    // Both definitions refer to a nonexistent domain, so neither task can run.
    String id = recurring ? "ds-recurring-task-id" : "ds-task-id";
    String parent = recurring ? "Recurring Tasks" : "Scheduled Tasks";
    Entry entry = makeEntry(
        "dn: " + id + "=privilege-check,cn=" + parent + ",cn=tasks",
        "objectClass: top",
        "objectClass: extensibleObject",
        id + ": privilege-check",
        "ds-recurring-task-schedule: * * * * *",
        "ds-task-class-name: " + InitializeTask.class.getName(),
        ATTR_TASK_INITIALIZE_DOMAIN_DN + ": o=nonexistent-replication-domain");
    TaskBackend backend = (TaskBackend) getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(DN.valueOf("cn=tasks"));

    DirectoryException rejection = expectThrows(DirectoryException.class,
        () -> backend.addEntry(entry, addOperationWithPrivilege(privilege)));
    assertEquals(rejection.getResultCode(), expected);
  }

  @Test
  public void rejectReplicationTasksWithoutPrivileges()
  {
    AddOperation operation = addOperationWithPrivilege(null);
    Task[] tasks = { new InitializeTask(), new InitializeTargetTask(), new ResetChangeNumberTask(),
        new SetGenerationIdTask(), new PurgeConflictsHistoricalTask() };
    for (Task task : tasks)
    {
      DirectoryException rejection = expectThrows(DirectoryException.class, () -> task.authorizeSubmission(operation));
      assertEquals(rejection.getResultCode(), ResultCode.INSUFFICIENT_ACCESS_RIGHTS, task.getClass().getSimpleName());
    }
  }

  @DataProvider
  public Object[][] restrictedRecurringTasks()
  {
    return new Object[][] {
        { AddSchemaFileTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { BackupTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { DisconnectClientTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { EnterLockdownModeTask.class, ResultCode.UNWILLING_TO_PERFORM },
        { ExportTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { ImportTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { LeaveLockdownModeTask.class, ResultCode.UNWILLING_TO_PERFORM },
        { RebuildTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { RestoreTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS },
        { ShutdownTask.class, ResultCode.INSUFFICIENT_ACCESS_RIGHTS }
    };
  }

  @Test
  public void recheckAllowedTaskForNextIteration() throws Exception
  {
    RecurringTask definition = recurringDefinition(DummyTask.class, null, false);
    String allowedTask = "allowed-task:" + DummyTask.class.getName();
    dsconfig("set-global-configuration-prop", "--remove", allowedTask);
    try
    {
      DirectoryException next = expectThrows(DirectoryException.class,
          () -> definition.scheduleNextIteration(new GregorianCalendar()));
      assertEquals(next.getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
      DirectoryException submission = expectThrows(DirectoryException.class,
          () -> recurringDefinition(DummyTask.class, null, false));
      assertEquals(submission.getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
    }
    finally
    {
      dsconfig("set-global-configuration-prop", "--add", allowedTask);
    }
  }

  /** Counts instances so a disabled definition cannot silently initialize a task. */
  public static class CountingTask extends DummyTask
  {
    private static int instances;

    public CountingTask()
    {
      instances++;
    }
  }

  @Test
  public void retainDisabledRecurringTaskAcrossRestarts() throws Exception
  {
    File directory = createTemporaryDirectory("recurring-tasks");
    File file = new File(directory, "tasks.ldif");
    File previous = new File(directory, "tasks.ldif.save");
    try
    {
      // Create the normal LDIF hierarchy, then seed two definitions without pending iterations.
      loadScheduler(file);
      Files.write(file.toPath(), Arrays.asList(
          "dn: ds-recurring-task-id=nightly,cn=Recurring Tasks,cn=tasks",
          "objectClass: top",
          "objectClass: extensibleObject",
          "objectClass: ds-task",
          "objectClass: ds-recurring-task",
          "ds-task-id: nightly",
          "ds-recurring-task-id: nightly",
          "ds-recurring-task-schedule: 0 12 * * *",
          "ds-task-class-name: " + CountingTask.class.getName(),
          DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 123",
          "",
          "dn: ds-recurring-task-id=active,cn=Recurring Tasks,cn=tasks",
          "objectClass: top",
          "objectClass: extensibleObject",
          "objectClass: ds-task",
          "objectClass: ds-recurring-task",
          "ds-task-id: active",
          "ds-recurring-task-id: active",
          "ds-recurring-task-schedule: 0 13 * * *",
          "ds-task-class-name: " + DummyTask.class.getName(),
          ""), StandardOpenOption.APPEND);

      CountingTask.instances = 0;
      TaskScheduler disabled = loadScheduler(file);
      assertEquals(disabled.getScheduledTaskCount(), 1L);
      assertEquals(CountingTask.instances, 0);
      assertFalse(previous.exists(), "Reload must not write a partially populated scheduler");
      disabled.writeState();
      disabled.writeState();
      assertTrue(previous.exists());
      for (File copy : Arrays.asList(previous, file))
      {
        TaskScheduler reloaded = loadScheduler(copy);
        assertNightlyDefinition(reloaded);
        assertEquals(reloaded.getScheduledTaskCount(), 1L);
      }
      assertEquals(CountingTask.instances, 0);

      String allowedTask = "allowed-task:" + CountingTask.class.getName();
      dsconfig("set-global-configuration-prop", "--add", allowedTask);
      try
      {
        TaskScheduler restored = loadScheduler(file);
        assertNightlyDefinition(restored);
        assertEquals(restored.getScheduledTaskCount(), 2L);
        assertTrue(CountingTask.instances > 0);
      }
      finally
      {
        dsconfig("set-global-configuration-prop", "--remove", allowedTask);
      }
    }
    finally
    {
      deleteDirectory(directory);
    }
  }

  @DataProvider
  public Object[][] recurringTaskCancellations()
  {
    return new Object[][] {
        { "delete", false, 1 }, { "delete", true, 1 },
        { "modify", false, 1 }, { "modify", true, 1 },
        { "modify", false, 2 }
    };
  }

  @Test(dataProvider = "recurringTaskCancellations")
  public void retainRecurringTaskCancellationAcrossReload(String operation, boolean saveAgain, int count)
      throws Exception
  {
    TaskBackend backend = (TaskBackend) getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(DN.valueOf("cn=tasks"));
    String id = "skip-" + UUID.randomUUID();
    String schedule = dailySchedule();
    Entry entry = addEntry(recurringTaskLDIF(id, schedule));
    File directory = createTemporaryDirectory("recurring-cancellation");
    try
    {
      RecurringTask definition = backend.getRecurringTask(entry.getName());
      GregorianCalendar calendar = new GregorianCalendar();
      Task next = definition.scheduleNextIteration(calendar);
      List<String> canceled = new ArrayList<>();
      for (int i = 0; i < count; i++)
      {
        assertPending(backend.getScheduledTask(next.getTaskEntryDN()));
        String dn = "dn: " + next.getTaskEntryDN();
        if ("delete".equals(operation))
        {
          assertEquals(applyModifications(true, dn, "changetype: delete"), 0);
        }
        else
        {
          assertEquals(applyModifications(true, dn, "changetype: modify", "replace: ds-task-state",
              "ds-task-state: " + TaskState.CANCELED_BEFORE_STARTING), 0);
        }
        assertNull(backend.getScheduledTask(next.getTaskEntryDN()));
        canceled.add(next.getTaskID());
        calendar.setTimeInMillis(next.getScheduledStartTime());
        next = definition.scheduleNextIteration(calendar);
      }
      assertPending(backend.getScheduledTask(next.getTaskEntryDN()));

      if (saveAgain)
      {
        // An unrelated operation persists the live queue before the snapshot.
        Entry other = addEntry(recurringTaskLDIF("other-" + UUID.randomUUID(), schedule));
        deleteEntry(other);
      }
      File copy = new File(directory, "tasks.ldif");
      Files.copy(new File(backend.getTaskBackingFile()).toPath(), copy.toPath());
      TaskScheduler restored = loadScheduler(copy);
      assertNotNull(restored.getRecurringTask(id));
      for (String taskID : canceled)
      {
        assertNull(restored.getScheduledTask(taskID), taskID);
      }
      Task pending = restored.getScheduledTask(next.getTaskID());
      assertPending(pending);
      assertEquals(pending.getScheduledStartTime(), next.getScheduledStartTime());
    }
    finally
    {
      deleteEntry(entry);
      deleteDirectory(directory);
    }
  }

  @Test
  public void cancelLaterIterationWithEarlierRunPending() throws Exception
  {
    File directory = createTemporaryDirectory("multiple-future-iterations");
    File file = new File(directory, "tasks.ldif");
    try
    {
      // Older schedulers could save two future runs of the same definition.
      TaskScheduler scheduler = loadScheduler(file);
      RecurringTask daily = scheduler.entryToRecurringTask(makeEntry(recurringTaskLDIF("daily", dailySchedule())));
      scheduler.addRecurringTask(daily, true);
      Task earlier = daily.scheduleNextIteration(new GregorianCalendar());
      Task later = nextIteration(daily, earlier);
      scheduler.scheduleTask(later, true);

      TaskScheduler restored = loadScheduler(file);
      for (int i = 0; i < 2; i++)
      {
        assertPending(restored.getScheduledTask(later.getTaskID()));
        restored.removePendingTask(later.getTaskID());
        Task successor = nextIteration(daily, later);
        for (TaskScheduler queue : Arrays.asList(restored, loadScheduler(file)))
        {
          assertPending(queue.getScheduledTask(earlier.getTaskID()));
          assertNull(queue.getScheduledTask(later.getTaskID()));
          assertPending(queue.getScheduledTask(successor.getTaskID()));
          assertEquals(queue.getScheduledTaskCount(), 2L);
        }
        later = successor;
      }
    }
    finally
    {
      deleteDirectory(directory);
    }
  }

  private static Task nextIteration(RecurringTask definition, Task previous) throws DirectoryException
  {
    GregorianCalendar calendar = new GregorianCalendar();
    calendar.setTimeInMillis(previous.getScheduledStartTime());
    return definition.scheduleNextIteration(calendar);
  }

  private Task saveOverdueIteration(TaskScheduler scheduler) throws Exception
  {
    RecurringTask daily = scheduler.entryToRecurringTask(makeEntry(recurringTaskLDIF("daily", dailySchedule())));
    scheduler.addRecurringTask(daily, false);
    GregorianCalendar past = new GregorianCalendar();
    past.add(GregorianCalendar.DAY_OF_MONTH, -2);
    Task overdue = daily.scheduleNextIteration(past);
    scheduler.scheduleTask(overdue, true);
    when(scheduler.getTaskBackend().getRetentionTime()).thenReturn(3600L);
    return overdue;
  }

  @DataProvider
  public Object[][] overdueIterationOutcomes()
  {
    return new Object[][] { { true }, { false } };
  }

  @Test(dataProvider = "overdueIterationOutcomes")
  public void retainCancellationWhenOverdueIterationEnds(boolean runOverdue) throws Exception
  {
    File directory = createTemporaryDirectory("overdue-iteration");
    File file = new File(directory, "tasks.ldif");
    try
    {
      TaskScheduler scheduler = loadScheduler(file);
      Task overdue = saveOverdueIteration(scheduler);
      try (PausedTaskScheduler restored = new PausedTaskScheduler(scheduler.getTaskBackend()))
      {
        // Loading only an overdue iteration must also schedule the next future run.
        RecurringTask definition = restored.getRecurringTask("daily");
        Task next = definition.scheduleNextIteration(new GregorianCalendar());
        Task successor = nextIteration(definition, next);
        assertPending(restored.getScheduledTask(overdue.getTaskID()));
        assertPending(restored.getScheduledTask(next.getTaskID()));

        // A later run of another definition cannot serve as our successor.
        RecurringTask other = restored.entryToRecurringTask(makeEntry(recurringTaskLDIF("other", dailySchedule())));
        restored.addRecurringTask(other, false);
        Task unrelated = nextIteration(other, next);
        restored.scheduleTask(unrelated, true);
        if (runOverdue)
        {
          restored.startAndAwaitWorker();
          assertEquals(restored.getScheduledTask(overdue.getTaskID()).getTaskState(), TaskState.RUNNING);
        }

        restored.removePendingTask(next.getTaskID());
        assertNull(restored.getScheduledTask(next.getTaskID()));
        assertPending(restored.getScheduledTask(successor.getTaskID()));
        if (runOverdue)
        {
          restored.finishIteration();
        }
        else
        {
          restored.removePendingTask(overdue.getTaskID());
        }

        for (TaskScheduler queue : Arrays.asList(restored, loadScheduler(file)))
        {
          assertNull(queue.getScheduledTask(next.getTaskID()), next.getTaskID());
          assertPending(queue.getScheduledTask(successor.getTaskID()));
          if (runOverdue)
          {
            assertEquals(queue.getScheduledTask(overdue.getTaskID()).getTaskState(), TaskState.COMPLETED_SUCCESSFULLY);
          }
          assertPending(queue.getScheduledTask(unrelated.getTaskID()));
          assertEquals(queue.getScheduledTaskCount(), runOverdue ? 3L : 2L);
        }
      }
    }
    finally
    {
      deleteDirectory(directory);
    }
  }

  @Test
  public void retainPendingTasksWhenWorkerFinishesDuringShutdown() throws Exception
  {
    File directory = createTemporaryDirectory("task-shutdown");
    File file = new File(directory, "tasks.ldif");
    try
    {
      TaskScheduler scheduler = loadScheduler(file);
      Task overdue = saveOverdueIteration(scheduler);
      try (PausedTaskScheduler restored = new PausedTaskScheduler(scheduler.getTaskBackend()))
      {
        RecurringTask daily = restored.getRecurringTask("daily");
        Task next = daily.scheduleNextIteration(new GregorianCalendar());
        Task successor = nextIteration(daily, next);
        restored.startAndAwaitWorker();
        restored.removePendingTask(next.getTaskID());
        assertPending(restored.getScheduledTask(successor.getTaskID()));

        Entry oneTime = makeEntry("dn: ds-task-id=once,cn=Scheduled Tasks,cn=tasks",
            "objectClass: top", "objectClass: ds-task", "ds-task-id: once",
            "ds-task-class-name: " + DummyTask.class.getName(),
            "ds-task-scheduled-start-time: 20990101000000Z");
        restored.scheduleTask(restored.entryToScheduledTask(oneTime, null), true);
        assertPending(restored.getScheduledTask("once"));
        restored.finishDuringShutdown();

        TaskScheduler reloaded = loadScheduler(file);
        assertNull(reloaded.getScheduledTask(next.getTaskID()));
        assertPending(reloaded.getScheduledTask(successor.getTaskID()));
        assertPending(reloaded.getScheduledTask("once"));
        assertEquals(reloaded.getScheduledTask(overdue.getTaskID()).getTaskState(), TaskState.COMPLETED_SUCCESSFULLY);
        assertEquals(reloaded.getScheduledTaskCount(), 3L);
      }
    }
    finally
    {
      deleteDirectory(directory);
    }
  }

  /** Hold the worker just before it advances the schedule for the overdue run. */
  private static final class PausedTaskScheduler extends TaskScheduler implements AutoCloseable
  {
    private final CountDownLatch running = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch finished = new CountDownLatch(1);

    PausedTaskScheduler(TaskBackend backend) throws Exception
    {
      super(getServerContext(), backend);
      DirectoryServer.deregisterAlertGenerator(this);
    }

    void startAndAwaitWorker() throws InterruptedException
    {
      start();
      assertTrue(running.await(30, TimeUnit.SECONDS), "Overdue iteration did not start");
    }

    void finishIteration() throws InterruptedException
    {
      release.countDown();
      assertTrue(finished.await(30, TimeUnit.SECONDS), "Overdue iteration did not finish");
    }

    void finishDuringShutdown() throws Exception
    {
      CountDownLatch stopped = new CountDownLatch(1);
      FutureTask<Void> shutdown = new FutureTask<>(() -> {
        stopScheduler();
        stopped.countDown();
        interruptRunningTasks(TaskState.STOPPED_BY_SHUTDOWN, LocalizableMessage.raw("Shutdown"), true);
        return null;
      });
      new Thread(shutdown, "Task backend shutdown").start();
      assertTrue(stopped.await(30, TimeUnit.SECONDS), "Scheduler did not stop dispatching tasks");
      finishIteration();
      shutdown.get(30, TimeUnit.SECONDS);
    }

    @Override
    public boolean threadDone(TaskThread thread, Task task, TaskState state)
    {
      running.countDown();
      try
      {
        release.await();
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
        return false;
      }
      boolean keepRunning = super.threadDone(thread, task, state);
      finished.countDown();
      return keepRunning;
    }

    @Override
    public void close()
    {
      release.countDown();
      if (isAlive())
      {
        stopScheduler();
      }
    }
  }

  private static String dailySchedule()
  {
    // Keep the first daily occurrence at least six hours away.
    return LocalTime.now().getHour() < 12 ? "0 18 * * *" : "0 12 * * *";
  }

  private static void assertPending(Task task)
  {
    assertNotNull(task);
    assertTrue(TaskState.isPending(task.getTaskState()));
  }

  private TaskScheduler loadScheduler(File file) throws Exception
  {
    TaskBackend backend = mock(TaskBackend.class);
    when(backend.getTaskBackingFile()).thenReturn(file.getAbsolutePath());
    when(backend.getConfigEntryDN()).thenReturn(DN.valueOf("cn=tasks,cn=Backends,cn=config"));
    when(backend.getTaskRootDN()).thenReturn(DN.valueOf("cn=tasks"));
    when(backend.getScheduledTasksParentDN()).thenReturn(DN.valueOf("cn=Scheduled Tasks,cn=tasks"));
    when(backend.getRecurringTasksParentDN()).thenReturn(DN.valueOf("cn=Recurring Tasks,cn=tasks"));
    TaskScheduler scheduler = new TaskScheduler(getServerContext(), backend);
    DirectoryServer.deregisterAlertGenerator(scheduler);
    return scheduler;
  }

  private void assertNightlyDefinition(TaskScheduler scheduler)
  {
    RecurringTask nightly = scheduler.getRecurringTask("nightly");
    assertNotNull(nightly);
    Entry entry = nightly.getRecurringTaskEntry();
    assertEquals(entry.parseAttribute("ds-recurring-task-id").asString(), "nightly");
    assertEquals(entry.parseAttribute("ds-recurring-task-schedule").asString(), "0 12 * * *");
    assertEquals(entry.parseAttribute(DummyTask.TASK_SLEEP_TIME_ATTRIBUTE).asString(), "123");
  }

  @Test
  public void releaseOperationAfterInitialization() throws Exception
  {
    AddOperation operation = mock(AddOperation.class);
    class TestTask extends DummyTask
    {
      private int calls;

      @Override
      public void initializeTask() throws DirectoryException
      {
        assertSame(getOperation(), operation);
        if (++calls == 2)
        {
          throw new DirectoryException(ResultCode.OTHER, LocalizableMessage.raw("Initialization failed"));
        }
      }
    }

    Task task = new TestTask();
    task.initializeTaskForSubmission(operation);
    assertNull(task.getOperation());

    expectThrows(DirectoryException.class, () -> task.initializeTaskForSubmission(operation));
    assertNull(task.getOperation());
  }

  @Test(dataProvider = "restrictedRecurringTasks")
  public void rejectUnauthorizedRecurringDefinition(Class<? extends Task> taskClass, ResultCode expected)
      throws Exception
  {
    DirectoryException rejection = expectThrows(DirectoryException.class,
        () -> recurringDefinition(taskClass, null, false));
    assertEquals(rejection.getResultCode(), expected);
  }

  @Test
  public void checkRecurringRestartPrivilege() throws Exception
  {
    DirectoryException rejection = expectThrows(DirectoryException.class,
        () -> recurringDefinition(ShutdownTask.class, Privilege.SERVER_SHUTDOWN, true));
    assertEquals(rejection.getResultCode(), ResultCode.INSUFFICIENT_ACCESS_RIGHTS);
    recurringDefinition(ShutdownTask.class, Privilege.SERVER_RESTART, true);
    recurringDefinition(ShutdownTask.class, Privilege.SERVER_SHUTDOWN, false);
  }

  // Decode the definition without registering it or running any task.
  private RecurringTask recurringDefinition(Class<? extends Task> taskClass, Privilege privilege, boolean restart)
      throws Exception
  {
    Entry entry = makeEntry(
        "dn: ds-recurring-task-id=check,cn=Recurring Tasks,cn=tasks",
        "objectClass: top",
        "objectClass: extensibleObject",
        "ds-recurring-task-id: check",
        "ds-recurring-task-schedule: * * * * *",
        "ds-task-class-name: " + taskClass.getName(),
        "ds-task-restart-server: " + restart);
    TaskScheduler scheduler = mock(TaskScheduler.class);
    TaskBackend backend = (TaskBackend) getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(DN.valueOf("cn=tasks"));
    when(scheduler.getTaskBackend()).thenReturn(backend);
    return new RecurringTask(getServerContext(), scheduler, entry, addOperationWithPrivilege(privilege));
  }

  @Test
  public void allowCancelledReplicationTaskRecordWithoutExecutionPrivilege() throws Exception
  {
    Entry entry = makeEntry(
        "dn: ds-task-id=cancelled-privilege-check,cn=Scheduled Tasks,cn=tasks",
        "objectClass: top",
        "objectClass: extensibleObject",
        "ds-task-id: cancelled-privilege-check",
        "ds-task-class-name: " + InitializeTask.class.getName(),
        "ds-task-state: canceled_before_starting");
    TaskBackend backend = (TaskBackend) getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(DN.valueOf("cn=tasks"));

    backend.addEntry(entry, addOperationWithPrivilege(null));
    try
    {
      Task task = TasksTestCase.getTask(entry.getName());
      assertEquals(task.getTaskState(), TaskState.CANCELED_BEFORE_STARTING);
      assertTrue(task.getCompletionTime() > 0, "A cancelled task needs a completion time for retention");
    }
    finally
    {
      backend.deleteEntry(entry.getName(), null);
    }
  }

  private static AddOperation addOperationWithPrivilege(Privilege privilege)
  {
    ClientConnection connection = mock(ClientConnection.class);
    AddOperation operation = mock(AddOperation.class);
    when(operation.getClientConnection()).thenReturn(connection);
    if (privilege != null)
    {
      when(connection.hasPrivilege(privilege, operation)).thenReturn(true);
    }
    return operation;
  }

  /**
   * Ensures that the Directory Server is running, and that we are allowed to
   * schedule the dummy task.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @BeforeClass
  public void startServer()
         throws Exception
  {
    TestCaseUtils.startServer();
    TestCaseUtils.initializeTestBackend(true);

    TestCaseUtils.dsconfig(
      "set-global-configuration-prop",
      "--add", "allowed-task:org.opends.server.tasks.DummyTask");
  }



  /**
   * Remove the dummy task from the set of allowed tasks.
   * @throws Exception If an unexpected error occurred.
   */
  @AfterClass
  public void cleanUp()
         throws Exception
  {
    TestCaseUtils.dsconfig(
      "set-global-configuration-prop",
      "--remove", "allowed-task:org.opends.server.tasks.DummyTask");
  }



  /**
   * Tests to ensure that we can delete a task that is scheduled but hasn't
   * yet started.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testDeletePendingTask()
         throws Exception
  {
    // Schedule a task to start one hour from now that will simply sleep for
    // 30 seconds.
    String taskID = "testDeletePendingTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    long startTime = System.currentTimeMillis() + 3600000L;
    SimpleDateFormat dateFormat = new SimpleDateFormat(DATE_FORMAT_GMT_TIME);
    dateFormat.setTimeZone(TimeZone.getTimeZone(TIME_ZONE_UTC));
    String startTimeStr = dateFormat.format(new Date(startTime));

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask",
      "ds-task-scheduled-start-time: " + startTimeStr,
      DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 30000");

    Task task = TasksTestCase.getTask(DN.valueOf(taskDN));
    assertTrue(TaskState.isPending(task.getTaskState()));

    // Perform a modification to delete that task.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertEquals(resultCode, 0);
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Tests to ensure that we cannot delete a task that is currently running.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testDeleteRunningTask()
         throws Exception
  {
    // Schedule a task to start immediately that will simply sleep for 5
    // minutes.
    String taskID = "testDeleteRunningTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask",
      DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 300000");


    // Wait until we're sure that the task has started running.
    long startTime = System.currentTimeMillis();
    Task task = TasksTestCase.getTask(DN.valueOf(taskDN));
    while (TaskState.isPending(task.getTaskState()))
    {
      Thread.sleep(10);
      if (System.currentTimeMillis() > startTime + 300000L)
      {
        throw new AssertionError("Waited too long for the task to start");
      }
    }

    assertTrue(TaskState.isRunning(task.getTaskState()));


    // Perform a modification to delete that task.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertNotEquals(resultCode, 0);
    assertTrue(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Tests to ensure that we can delete a task that has completed.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testDeleteCompletedTask() throws Exception
  {
    // Schedule a task to start immediately that will simply sleep for 30s
    String taskID = "testDeleteCompltedTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask");


    // Wait until the task is done.
    TasksTestCase.getDoneTask(DN.valueOf(taskDN));

    // Perform a modification to delete that task.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertEquals(resultCode, 0);
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Tests to ensure that we can modify a task that is scheduled but hasn't
   * yet started to change the task state as well as other attributes in the
   * task entry.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testModifyPendingTask()
         throws Exception
  {
    // Schedule a task to start one hour from now that will simply sleep for
    // 30 seconds.
    String taskID = "testModifyPendingTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    long startTime = System.currentTimeMillis() + 3600000L;
    SimpleDateFormat dateFormat = new SimpleDateFormat(DATE_FORMAT_GMT_TIME);
    dateFormat.setTimeZone(TimeZone.getTimeZone(TIME_ZONE_UTC));
    String startTimeStr = dateFormat.format(new Date(startTime));

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask",
      "ds-task-scheduled-start-time: " + startTimeStr,
      DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 30000");

    Task task = TasksTestCase.getTask(DN.valueOf(taskDN));
    assertTrue(TaskState.isPending(task.getTaskState()));

    // Perform a modification to update a non-state attribute.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: modify",
      "add: description",
      "description: foo");
    assertEquals(resultCode, 0);


    // Perform a modification to update the task state.
    resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: modify",
      "replace: ds-task-state",
      "ds-task-state: " + TaskState.CANCELED_BEFORE_STARTING);
    assertEquals(resultCode, 0);

    // Delete the task unless it is already deleted by the task scheduler.
    resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Tests to ensure that we cannot modify a task that is currently running
   * other than to change its state.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testModifyRunningTask()
         throws Exception
  {
    // Schedule a task to start immediately that will simply sleep for 5 minutes
    String taskID = "testModifyRunningTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask",
      DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 300000");

    // Wait until we're sure that the task has started running.
    long startTime = System.currentTimeMillis();
    Task task = TasksTestCase.getTask(DN.valueOf(taskDN));
    while (TaskState.isPending(task.getTaskState()))
    {
      Thread.sleep(10);
      if (System.currentTimeMillis() > startTime + 300000L)
      {
        throw new AssertionError("Waited too long for the task to start");
      }
    }

    assertTrue(TaskState.isRunning(task.getTaskState()));


    // Perform a modification to change something other than the state.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: modify",
      "replace: description",
      "description: foo");
    assertNotEquals(resultCode, 0);


    // Perform a modification to cancel the task.
    resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: modify",
      "replace: ds-task-state",
      "ds-task-state: cancel");
    assertEquals(resultCode, 0);


    // We may have to wait for the task to register as done, but it should
    // definitely be done before it would have stopped normally.
    task = TasksTestCase.getDoneTask(DN.valueOf(taskDN));
    assertTrue(System.currentTimeMillis() - startTime < 300000L);


    // Perform a modification to delete that task unless
    // it is already deleted by the task scheduler.
    resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Tests to ensure that we cannot modify a task that has completed.
   *
   * @throws  Exception  If an unexpected problem occurs.
   */
  @Test
  public void testModifyCompletedTask() throws Exception
  {
    // Schedule a task to start and complete immediately.
    String taskID = "testModifyCompltedTask";
    String taskDN = "ds-task-id=" + taskID + ",cn=Scheduled Tasks,cn=tasks";

    TestCaseUtils.addEntry(
      "dn: " + taskDN,
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: extensibleObject",
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask");

    // Wait until the task is done
    TasksTestCase.getDoneTask(DN.valueOf(taskDN));

    // Perform a modification to update a non-state attribute.
    int resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: modify",
      "add: description",
      "description: foo");
    assertNotEquals(resultCode, 0);


    // Perform a modification to delete that task.
    resultCode = TestCaseUtils.applyModifications(true,
      "dn: " + taskDN,
      "changetype: delete");
    assertEquals(resultCode, 0);
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
  }



  /**
   * Creates test schedules for recurring tasks tests.
   *
   * @return The set of invalid and valid schedules.
   */
  @DataProvider(name="recurringTaskSchedules")
  public Object[][] createRecurringTaskSchedules() {
    return new Object[][] {
        { "* * * *",               false },
        { "* * * * * *",           false },
        { "*:*:*:*:*",             false },
        { "60 * * * *",            false },
        { "-1 * * * *",            false },
        { "1-60 * * * *",          false },
        { "1,60 * * * *",          false },
        { "* 24 * * *",            false },
        { "* -1 * * *",            false },
        { "* 1-24 * * *",          false },
        { "* 1,24 * * *",          false },
        { "* * 32 * *",            false },
        { "* * 0 * *",             false },
        { "* * 1-32 * *",          false },
        { "* * 1,32 * *",          false },
        { "* * * 13 *",            false },
        { "* * * 0 *",             false },
        { "* * * 1-13 *",          false },
        { "* * * 1,13 *",          false },
        { "* * * * 7",             false },
        { "* * * * -1",            false },
        { "* * * * 1-7",           false },
        { "* * * * 1,7",           false },
        { "* * 31 2 *",            false },
        { "*/foo * * * *",         false },
        { "1-3,10/4,13 * * * *",   false },
        { "1-5/,10,13 * * * *",    false },
        { "1-5/foo,10,13 * * * *", false },
        { "* * 29 2 *",            true },
        { "* * * * *",             true },
        { "59 * * * *",            true },
        { "0 * * * *",             true },
        { "0-59 * * * *",          true },
        { "0,59 * * * *",          true },
        { "* 23 * * *",            true },
        { "* 0 * * *",             true },
        { "* 0-23 * * *",          true },
        { "* 0,23 * * *",          true },
        { "* * 31 * *",            true },
        { "* * 1 * *",             true },
        { "* * 1-31 * *",          true },
        { "* * 1,31 * *",          true },
        { "* * * 12 *",            true },
        { "* * * 1 *",             true },
        { "* * * 1-12 *",          true },
        { "* * * 1,12 *",          true },
        { "* * * * 6",             true },
        { "* * * * 0",             true },
        { "* * * * 0-6",           true },
        { "* * * * 0,6",           true },
        { "*/2 * * * *",           true },
        { "1-3,10-13 * * * *",     true },
        { "1-3,10,13 * * * *",     true },
        { "1-5/2,10,13 * * * *",   true },
        { "1-5/2,11-15/2 * * * *", true }
    };
  }



  /**
   * Tests basic recurring task functionality and parser.
   *
   * @throws Exception
   *           If an unexpected problem occurs.
   */
  @Test
  public void testRecurringTask() throws Exception
  {
    GregorianCalendar calendar = new GregorianCalendar();
    calendar.setFirstDayOfWeek(GregorianCalendar.SUNDAY);
    calendar.setLenient(false);
    calendar.add(GregorianCalendar.MONTH, 1);
    calendar.add(GregorianCalendar.HOUR_OF_DAY, 1);
    calendar.set(GregorianCalendar.MINUTE, 0);
    calendar.set(GregorianCalendar.SECOND, 0);

    int scheduledMonth =
      calendar.get(GregorianCalendar.MONTH) + 1;

    String taskID = "testRecurringTask";
    String taskDN =
        "ds-recurring-task-id=" + taskID
            + ",cn=Recurring Tasks,cn=tasks";
    String taskSchedule = "00 * * " + scheduledMonth + " *";

    TaskBackend taskBackend = (TaskBackend) TestCaseUtils.getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(DN.valueOf("cn=tasks"));
    long tasksCountBefore = taskBackend.getNumberOfEntriesInBaseDN(DN.valueOf("cn=Scheduled Tasks,cn=tasks"));

    assertTrue(addRecurringTask(taskID, taskSchedule));

    // Make sure recurring task iteration got scheduled.
    long tasksCountAfter = taskBackend.getNumberOfEntriesInBaseDN(DN.valueOf("cn=Scheduled Tasks,cn=tasks"));
    assertEquals(tasksCountAfter, tasksCountBefore + 1);

    // Perform a modification to update a non-state attribute.
    int resultCode =
        TestCaseUtils.applyModifications(true, "dn: " + taskDN,
            "changetype: modify",
            "replace: ds-recurring-task-schedule",
            "ds-recurring-task-schedule: * * * * *");
    assertNotEquals(resultCode, 0);

    // Delete recurring task.
    resultCode =
        TestCaseUtils.applyModifications(true, "dn: " + taskDN,
            "changetype: delete");
    assertEquals(resultCode, 0);
    assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));

    // Make sure recurring task iteration got canceled and removed.
    tasksCountAfter = taskBackend.getNumberOfEntriesInBaseDN(DN.valueOf("cn=Scheduled Tasks,cn=tasks"));
    assertEquals(tasksCountAfter, tasksCountBefore);
  }



  /**
   * Tests basic recurring task functionality and parser.
   *
   * @param schedule
   *          The schedule string.
   * @param isValid
   *          <code>true</code> if the schedule is expected to be valid.
   * @throws Exception
   *           If an unexpected problem occurs.
   */
  @Test(dataProvider = "recurringTaskSchedules")
  public void testRecurringTaskSchedules(String schedule,
      boolean isValid) throws Exception
  {
    String taskID = "testRecurringTask" + "-" + UUID.randomUUID();
    String taskDN =
        "ds-recurring-task-id=" + taskID
            + ",cn=Recurring Tasks,cn=tasks";

    try
    {
      assertEquals(addRecurringTask(taskID, schedule), isValid);
      if (isValid)
      {
        // Delete recurring task.
        int resultCode =
            TestCaseUtils.applyModifications(true, "dn: " + taskDN,
                "changetype: delete");
        assertEquals(resultCode, 0);
        assertFalse(DirectoryServer.entryExists(DN.valueOf(taskDN)));
      }
    }
    finally
    {
      try
      {
        // Force deletion of recurring task.
        TestCaseUtils.applyModifications(true, "dn: " + taskDN,
            "changetype: delete");
      }
      finally
      {
        // Do nothing.
      }
    }
  }



  /**
   * Adds recurring task to the task backend.
   *
   * @param  taskID  recurring task id.
   *
   * @param  taskSchedule  recurring task schedule.
   *
   * @throws  Exception  If an unexpected problem occurs.
   *
   * @return <CODE>true</CODE> if task successfully added to
   *         the task backend, <CODE>false</CODE> otherwise.
   */
  @Test(enabled=false) // This isn't a test method, but TestNG thinks it is.
  private boolean addRecurringTask(String taskID, String taskSchedule)
          throws Exception
  {
    String taskDN = "ds-recurring-task-id=" +
      taskID + ",cn=Recurring Tasks,cn=tasks";

    ResultCode rc = TestCaseUtils.addEntryOperation(recurringTaskLDIF(taskID, taskSchedule));
    return rc == ResultCode.SUCCESS
        && DirectoryServer.entryExists(DN.valueOf(taskDN));
  }

  private static String[] recurringTaskLDIF(String taskID, String taskSchedule)
  {
    return new String[] {
      "dn: ds-recurring-task-id=" + taskID + ",cn=Recurring Tasks,cn=tasks",
      "objectClass: top",
      "objectClass: ds-task",
      "objectClass: ds-recurring-task",
      "objectClass: extensibleObject",
      "ds-recurring-task-id: " + taskID,
      "ds-recurring-task-schedule: " + taskSchedule,
      "ds-task-id: " + taskID,
      "ds-task-class-name: org.opends.server.tasks.DummyTask",
      DummyTask.TASK_SLEEP_TIME_ATTRIBUTE + ": 0"
    };
  }
}
