package ssbudget.e2e

import org.openqa.selenium.By
import ssbudget.shared.model.Currency

import java.time.{LocalDate, ZoneOffset}

class TransactionsPageSpec extends E2ESpec {

  // `contains(., ...)` not `contains(text(), ...)`: the header span's first text node is the ▾/▸ caret, and `text()` in an argument position only
  // yields that first node.
  private def foldToggle = categoriesCard.findElement(By.xpath(".//span[contains(., 'Categories & monthly budgets')]"))

  "The categories card" should "start expanded" in {
    openTransactions()

    textShouldAppear(foldToggle, "▾")
    textShouldAppear(categoriesCard, "Expected / mo")
  }

  it should "fold away the table, and stay folded across a reload" in {
    openTransactions()

    foldToggle.click()
    textShouldAppear(foldToggle, "▸")

    textShouldDisappear(categoriesCard, "Expected / mo")         // the table is gone
    assertAbsent(categoriesCard, By.cssSelector(".card-footer")) // so is the add-category row
    assertAbsent(categoriesCard, By.xpath(".//button[contains(.,'budget types')]"))

    driver.navigate().refresh()
    waitForPage("Transactions")

    textShouldAppear(foldToggle, "▸")
    textShouldDisappear(categoriesCard, "Expected / mo")
  }

  it should "unfold again, and stay unfolded across a reload" in {
    openTransactions()

    foldToggle.click() // fold
    textShouldAppear(foldToggle, "▸")
    foldToggle.click() // unfold
    textShouldAppear(categoriesCard, "Expected / mo")

    driver.navigate().refresh()
    waitForPage("Transactions")

    textShouldAppear(foldToggle, "▾")
    textShouldAppear(categoriesCard, "Expected / mo")
  }

  "The transaction list" should "open on all categories" in {
    val categoryId = TransactionSeed.addCategory("Opening Groceries")
    TransactionSeed.addTransaction("OPENING CATEGORIZED SHOP", -1200, categoryId = Some(categoryId))
    TransactionSeed.addTransaction("OPENING UNCATEGORIZED SHOP", -3400)
    openTransactions()

    textShouldAppear(txTable, "OPENING CATEGORIZED SHOP")
    textShouldAppear(txTable, "OPENING UNCATEGORIZED SHOP")
    selectedOptionTexts(driver.findElement(By.id("tx-filters"))) should contain("All categories")
    driver.getCurrentUrl should not include "category="
  }

  it should "show the PLN amount under a EUR row, at the rate of its day" in {
    val today = LocalDate.now(ZoneOffset.UTC)
    TransactionSeed.addRate(Currency.EUR, today.minusDays(10), 44679)
    TransactionSeed.addTransaction("EURO CAFE LISBOA", -3843, currency = Currency.EUR)
    openTransactions()

    rowShouldExist(txTable, "EURO CAFE LISBOA")
    val row = rows(txTable).find(_.getText.contains("EURO CAFE LISBOA")).get
    // -38.43 EUR × 4.4679 = -171.70 PLN
    textShouldAppear(row, "≈")
    textShouldAppear(row, "171.70")
  }
}
