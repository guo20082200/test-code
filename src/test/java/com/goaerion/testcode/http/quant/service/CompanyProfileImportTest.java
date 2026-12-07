package com.goaerion.testcode.http.quant.service;

import com.goaerion.testcode.http.quant.entity.TdCompanyProfile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * AAPL / MSFT 公司概况静态快照 → td_company_profile 装载测试。
 * <p>
 * 与回滚式测试不同：本用例<b>故意不加 @Transactional</b>，数据真实落库（这正是用例目的）；
 * 写入走 {@link CompanyProfileService#save}（ON CONFLICT (symbol, mic_code) DO UPDATE），
 * 幂等可重复执行，重复运行覆盖业务字段、保留首插 id。
 * <p>
 * 数据口径：AAPL 取自 /profile 接口返回快照；MSFT 为公开口径静态快照。
 * 后续接入真实同步后可被接口数据覆盖（upsert 语义）。
 * <p>
 * 手动触发方式（依赖内网数据库）：
 * <pre>
 * QUANT_DB_INTEGRATION=true bash mvnw test -Dtest=CompanyProfileImportTest
 * </pre>
 */
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "QUANT_DB_INTEGRATION", matches = "true")
@SpringBootTest
class CompanyProfileImportTest {

    @Autowired
    private CompanyProfileService companyProfileService;

    @Test
    void importAppleAndMicrosoftProfiles() {
        // 1. 幂等写入 AAPL 与 MSFT
        TdCompanyProfile aapl = buildApple();
        TdCompanyProfile msft = buildMicrosoft();
        companyProfileService.save(aapl);
        companyProfileService.save(msft);

        // 2. 回读核对 AAPL
        TdCompanyProfile aaplDb = companyProfileService.get("AAPL", "XNGS");
        assertNotNull(aaplDb, "AAPL 应已入库");
        assertEquals("Apple Inc.", aaplDb.getName());
        assertEquals("NASDAQ", aaplDb.getExchange());
        assertEquals("Consumer Electronics", aaplDb.getIndustry());
        assertEquals(167000, aaplDb.getEmployees());
        assertEquals("Mr. John  Ternus", aaplDb.getCeo());
        assertEquals("Cupertino", aaplDb.getCity());
        assertNotNull(aaplDb.getId(), "id 应为数据库自增生成");

        // 3. 回读核对 MSFT
        TdCompanyProfile msftDb = companyProfileService.get("MSFT", "XNGS");
        assertNotNull(msftDb, "MSFT 应已入库");
        assertEquals("Microsoft Corporation", msftDb.getName());
        assertEquals("Redmond", msftDb.getCity());
        assertEquals("Satya Nadella", msftDb.getCeo());
    }

    /** AAPL：/profile 接口返回快照 */
    private TdCompanyProfile buildApple() {
        TdCompanyProfile p = new TdCompanyProfile();
        p.setSymbol("AAPL");
        p.setExchange("NASDAQ");
        p.setMicCode("XNGS");
        p.setName("Apple Inc.");
        p.setSector("Technology");
        p.setIndustry("Consumer Electronics");
        p.setEmployees(167000);
        p.setWebsite("https://www.apple.com");
        p.setDescription("Apple Inc. is a technology company that designs, manufactures, and markets "
                + "consumer electronics, personal computers, tablets, wearables, accessories, and related "
                + "software and services. Its product ecosystem includes the iPhone, Mac, iPad, Apple Watch, "
                + "AirPods, and a range of digital services such as app distribution, cloud storage, media "
                + "streaming, and subscription offerings. Apple also serves enterprise, education, and "
                + "public-sector customers through hardware, software, and device management solutions. "
                + "The company is known for integrating hardware, software, and services into a connected "
                + "ecosystem that supports device sales, recurring service revenue, and customer retention. "
                + "Headquartered in Cupertino, California, Apple operates across major global markets and "
                + "remains one of the most influential companies in consumer technology and digital services.");
        p.setType("Common Stock");
        p.setCeo("Mr. John  Ternus");
        p.setAddress("One Apple Park Way");
        p.setAddress2("MS 927-4GC");
        p.setCity("Cupertino");
        p.setZip("95014");
        p.setState("CA");
        p.setCountry("United States");
        p.setPhone("(408) 996-1010");
        return p;
    }

    /** MSFT：公开口径静态快照（NASDAQ / Technology / Software） */
    private TdCompanyProfile buildMicrosoft() {
        TdCompanyProfile p = new TdCompanyProfile();
        p.setSymbol("MSFT");
        p.setExchange("NASDAQ");
        p.setMicCode("XNGS");
        p.setName("Microsoft Corporation");
        p.setSector("Technology");
        p.setIndustry("Software - Infrastructure");
        p.setEmployees(228000);
        p.setWebsite("https://www.microsoft.com");
        p.setDescription("Microsoft Corporation develops, licenses, and supports software, services, "
                + "devices, and solutions worldwide. Its product portfolio spans operating systems "
                + "(Windows), productivity and business applications (Microsoft 365, Office), cloud "
                + "platforms (Azure), server and business applications (Dynamics 365), developer tools, "
                + "gaming (Xbox), and devices (Surface). The company serves customers across enterprise, "
                + "education, and consumer markets, and is headquartered in Redmond, Washington. Microsoft "
                + "is one of the world's largest software and cloud computing companies.");
        p.setType("Common Stock");
        p.setCeo("Satya Nadella");
        p.setAddress("One Microsoft Way");
        p.setCity("Redmond");
        p.setZip("98052");
        p.setState("WA");
        p.setCountry("United States");
        p.setPhone("(800) 285-1597");
        return p;
    }
}