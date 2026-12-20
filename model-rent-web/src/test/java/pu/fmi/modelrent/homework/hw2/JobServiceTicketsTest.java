package pu.fmi.modelrent.homework.hw2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pu.fmi.modelrent.exception.ModelRentException;
import pu.fmi.modelrent.external.BillingService;
import pu.fmi.modelrent.external.NotificationService;
import pu.fmi.modelrent.external.PaymentDeclinedException;
import pu.fmi.modelrent.model.Client;
import pu.fmi.modelrent.model.Job;
import pu.fmi.modelrent.model.enums.JobStatus;
import pu.fmi.modelrent.model.enums.Role;
import pu.fmi.modelrent.repository.ModelRepository;
import pu.fmi.modelrent.service.JobService;
import pu.fmi.modelrent.service.PriceCalculator;

/**
 * Домашна работа 2: Поддръжката на ModelRent.
 *
 * <p>Всички тестове от домашното се пишат в този клас. Полетата, анотациите, {@code @BeforeEach} и
 * помощните методи ги добавяте вие. Пример за тест към тикет: {@link TicketExampleTest}.
 */
@ExtendWith(MockitoExtension.class)
class JobServiceTicketsTest {

  @Mock private BillingService billingService;
  @Mock private NotificationService notificationService;

  private JobService jobService;

  @BeforeEach
  void setUp() {
    jobService =
            new JobService(
                    new ModelRepository(), new PriceCalculator(), notificationService, billingService);
  }

  private Job submitAndStart(Client client, String modelName, long tokens) {
    Job job = jobService.submitJob(client, modelName, tokens);
    jobService.startJob(job.getId());
    return job;
  }

  // ==================== Част 1. Тестът, на който никой не вярва ====================

  // 1а. Тестът е бавен, защото при цена над 0 completeJob вика истинските услуги:
  //     BillingService.charge() спи 1,5 секунди, а NotificationService.send() още 2, т.е. около
  //     3,5 секунди на опит (паралелното пускане само скрива това, не го ускорява).
  //     Понякога пада, защото BillingService с new Random() отказва около 1 от 10 плащания с
  //     PaymentDeclinedException, completeJob хвърля "Payment declined" и задачата остава RUNNING
  //     (при 50 опита почти сигурно поне един пада).
  //     Решението е двете услуги да са mock: без забавяне и без случайност, така че резултатът е
  //     един и същ всеки път.

  // 1б. Новият тест: бърз и винаги с един и същ резултат.
  @Test
  void completeJobChargesClientBeforeNotifyingAndCompletesJob() {
    Client ana = new Client("Ана", Role.STUDENT);
    Job job = submitAndStart(ana, "maritsa-small-1", 10_000);

    Job completed = jobService.completeJob(job.getId());

    assertThat(completed).isSameAs(job);
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getPrice()).isEqualByComparingTo("0.50");
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);

    InOrder inOrder = inOrder(billingService, notificationService);
    inOrder.verify(billingService, times(1)).charge(ana, job.getPrice());
    inOrder.verify(notificationService, times(1)).send(ana, "Job #1 completed");
    verifyNoMoreInteractions(billingService, notificationService);
  }

  // ==================== Част 2. Пощенската кутия: основателно или не? ====================

  // Тикет #101: НЕОСНОВАТЕЛНО - задачата наистина остава RUNNING, а моделът е зает, но токените на Ана не са добавени и имейл не е изпратен.
  @Test
  void declinedCardKeepsJobRunningAndDoesNotAddTokensOrNotify() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = submitAndStart(ana, "maritsa-small-1", 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
            .when(billingService)
            .charge(ana, job.getPrice());

    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
            .isExactlyInstanceOf(ModelRentException.class)
            .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(ana, never()).addUsedTokens(anyLong());
    verify(billingService, times(1)).charge(ana, job.getPrice());
    verify(notificationService, never()).send(any(), any());
  }

  // Тикет #102: НЕОСНОВАТЕЛНО - задачата наистина струва 0.00, но тя не се таксува и няма опит за плащане.
  @Test
  void freeJobIsNotChargedButIsCompletedAndNotified() {
    Client maria = new Client("Мария", Role.PHD);
    Job job = submitAndStart(maria, "maritsa-small-1", 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");

    jobService.completeJob(job.getId());

    verify(billingService, never()).charge(any(), any());
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    verify(notificationService, times(1)).send(maria, "Job #1 completed");
  }

  // Тикет #103: НЕОСНОВАТЕЛНО - имейлът наистина не е изпратен, но задачата е приключена и Георги е таксуван коректно.
  @Test
  void emailServerFailureDoesNotStopJobFromCompleting() {
    Client georgi = new Client("Георги", Role.PARTNER);
    Job job = submitAndStart(georgi, "maritsa-small-1", 10_000);
    doThrow(new RuntimeException("SMTP server is down"))
            .when(notificationService)
            .send(georgi, "Job #1 completed");

    assertThatCode(() -> jobService.completeJob(job.getId())).doesNotThrowAnyException();

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(georgi.getUsedTokensThisMonth()).isEqualTo(10_000);
    assertThat(job.getPrice()).isEqualByComparingTo("1.00");
    verify(billingService, times(1)).charge(georgi, job.getPrice());
    verify(notificationService, times(1)).send(georgi, "Job #1 completed");
  }

  // Тикет #104: НЕОСНОВАТЕЛНО - първото приключване е отказано от банката без отчетени токени, а второто минава, затова плащането и токените са отчетени само веднъж.
  @Test
  void retryAfterDeclinedCardChargesAndCountsTokensOnlyOnce() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = submitAndStart(ana, "maritsa-small-1", 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
            .doNothing()
            .when(billingService)
            .charge(ana, job.getPrice());

    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
            .isExactlyInstanceOf(ModelRentException.class)
            .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(ana, never()).addUsedTokens(anyLong());
    verify(notificationService, never()).send(any(), any());

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000);
    verify(billingService, times(2)).charge(ana, job.getPrice());
    verify(ana, times(1)).addUsedTokens(10_000);
    verify(notificationService, times(1)).send(ana, "Job #1 completed");
  }

  // Тикет #105: ОСНОВАТЕЛНО - задачата наистина струва 0.00, а токените ѝ пак се добавят към използваните от квотата.
  @Test
  void freeJobStillCountsTowardsMonthlyTokens() {
    Client maria = new Client("Мария", Role.PHD);
    Job job = submitAndStart(maria, "maritsa-small-1", 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");

    jobService.completeJob(job.getId());

    assertThat(maria.getUsedTokensThisMonth()).isEqualTo(1);
  }
}