package ssbudget.backend.db.repository

import ssbudget.shared.model.*

class CategoryRepositorySpec extends RepositorySpec {

  private def category(id: String, name: String, color: Option[String] = None): Category =
    Category(CategoryId(id), name, color)

  "create and findById returns the category" in {
    val repo = new CategoryRepositoryImpl(xa)
    val c    = category("c-1", "Groceries", Some("#0a0"))
    for {
      _     <- repo.create(c, java.time.Instant.EPOCH)
      found <- repo.findById(CategoryId("c-1"))
    } yield found shouldBe Some(c)
  }

  "findAll returns categories ordered by name" in {
    val repo = new CategoryRepositoryImpl(xa)
    for {
      _   <- repo.create(category("c-1", "Zebra"), java.time.Instant.EPOCH)
      _   <- repo.create(category("c-2", "Alpha"), java.time.Instant.EPOCH)
      all <- repo.findAll
    } yield all.map(_.name) shouldBe List("Alpha", "Zebra")
  }

  "update changes name and color" in {
    val repo = new CategoryRepositoryImpl(xa)
    for {
      _     <- repo.create(category("c-1", "Old", None), java.time.Instant.EPOCH)
      _     <- repo.update(category("c-1", "New", Some("#f00")), java.time.Instant.EPOCH)
      found <- repo.findById(CategoryId("c-1"))
    } yield found shouldBe Some(category("c-1", "New", Some("#f00")))
  }

  "the budget-method settings survive a round trip, including a negative fixed figure" in {
    val repo = new CategoryRepositoryImpl(xa)
    val c    =
      Category(
        CategoryId("c-1"),
        "Tenant rent",
        None,
        Some(CategoryBudgetType.Bill),
        CategoryBudget(CategoryBudgetMethod.Fixed, Some(6), Some(-250000L)),
      )
    for {
      _     <- repo.create(c, java.time.Instant.EPOCH)
      found <- repo.findById(CategoryId("c-1"))
    } yield found shouldBe Some(c)
  }

  "a category created before V21 reads back as an average over all history" in {
    val repo = new CategoryRepositoryImpl(xa)
    for {
      _     <- repo.create(category("c-1", "Groceries"), java.time.Instant.EPOCH)
      found <- repo.findById(CategoryId("c-1"))
    } yield found.map(_.budget) shouldBe Some(CategoryBudget())
  }

  "update rewrites the budget-method settings, blanks included" in {
    val repo    = new CategoryRepositoryImpl(xa)
    val tuned   = category("c-1", "Groceries").copy(budget = CategoryBudget(CategoryBudgetMethod.Median, Some(3)))
    val cleared = tuned.copy(budget = CategoryBudget())
    for {
      _     <- repo.create(tuned, java.time.Instant.EPOCH)
      _     <- repo.update(cleared, java.time.Instant.EPOCH)
      found <- repo.findById(CategoryId("c-1"))
    } yield found shouldBe Some(cleared)
  }

  "a Bill's expected payment count survives create and update" in {
    val repo  = new CategoryRepositoryImpl(xa)
    val bill  = category("c-1", "Kindergarten").copy(budgetType = Some(CategoryBudgetType.Bill), billPayments = 2)
    val tuned = bill.copy(billPayments = 3)
    for {
      _       <- repo.create(bill, java.time.Instant.EPOCH)
      created <- repo.findById(CategoryId("c-1"))
      _       <- repo.update(tuned, java.time.Instant.EPOCH)
      updated <- repo.findById(CategoryId("c-1"))
    } yield {
      created shouldBe Some(bill)
      updated shouldBe Some(tuned)
    }
  }

  "a transfer category keeps its investment account, and loses it when the account is cleared" in {
    val repo     = new CategoryRepositoryImpl(xa)
    val accounts = new AccountRepositoryImpl(xa)
    val broker   = savingsAccount("inv-1", "Broker", Currency.EUR, 0).copy(role = AccountRole.Investment)
    val linked   = category("c-1", "From broker").copy(transferAccount = Some(broker.id))
    for {
      _       <- accounts.create(broker, java.time.Instant.EPOCH)
      _       <- repo.create(linked, java.time.Instant.EPOCH)
      _       <- repo.create(category("c-2", "Groceries"), java.time.Instant.EPOCH)
      created <- repo.findById(CategoryId("c-1"))
      // The account stops being an investment: its transfer categories become ordinary in the same write.
      _       <- accounts.update(broker.copy(role = AccountRole.Savings), java.time.Instant.EPOCH)
      cleared <- repo.findAll
    } yield {
      created shouldBe Some(linked)
      cleared.map(_.transferAccount) shouldBe List(None, None)
    }
  }

  "delete removes the category" in {
    val repo = new CategoryRepositoryImpl(xa)
    for {
      _     <- repo.create(category("c-1", "Temp"), java.time.Instant.EPOCH)
      _     <- repo.delete(CategoryId("c-1"))
      found <- repo.findById(CategoryId("c-1"))
    } yield found shouldBe None
  }
}
