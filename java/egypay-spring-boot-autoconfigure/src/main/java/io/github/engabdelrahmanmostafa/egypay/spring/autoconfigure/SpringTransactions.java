package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Transactions;
import java.sql.Connection;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * egypay inside Spring-managed transactions: a {@code @Transactional} method's egypay queries join
 * its JDBC transaction on the same DataSource, egypay's after-commit work (event delivery) waits
 * for Spring's commit and is dropped on rollback, and provider calls are refused while any Spring
 * transaction runs on the thread (a provider call never waits inside an open transaction).
 */
public final class SpringTransactions implements DisposableBean {
  private final DataSource dataSource;
  private final BooleanSupplier probe =
      TransactionSynchronizationManager::isActualTransactionActive;

  /** Install the integration on database, whose connections come from dataSource. */
  public SpringTransactions(Database database, DataSource dataSource) {
    this.dataSource = unwrap(dataSource);
    database.setJoiner(this::current);
    database.setCommitHook(SpringTransactions::afterCommit);
    Transactions.addProbe(probe);
  }

  private static DataSource unwrap(DataSource ds) {
    return ds instanceof TransactionAwareDataSourceProxy proxy ? proxy.getTargetDataSource() : ds;
  }

  /** The connection of the Spring transaction bound to the DataSource on this thread, or null. */
  Connection current() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      return null;
    }
    Object resource = TransactionSynchronizationManager.getResource(dataSource);
    if (!(resource instanceof ConnectionHolder holder)) {
      return null;
    }
    try {
      return holder.getConnection();
    } catch (IllegalStateException released) {
      return null;
    }
  }

  /** Run work after the current Spring transaction commits; false when none is synchronized. */
  static boolean afterCommit(Runnable work) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return false;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            work.run();
          }
        });
    return true;
  }

  @Override
  public void destroy() {
    Transactions.removeProbe(probe);
  }
}
