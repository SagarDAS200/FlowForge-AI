const {chromium}=require('playwright');
const assert=require('node:assert/strict');
(async()=>{
 const browser=await chromium.launch({headless:true,args:['--no-sandbox','--disable-dev-shm-usage']});
 try{
  const page=await browser.newPage({viewport:{width:1440,height:900}});
  const errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.goto(process.env.FLOWFORGE_SMOKE_URL || 'http://127.0.0.1:8080');
  if(!process.env.FLOWFORGE_API_KEY)throw new Error('Set FLOWFORGE_API_KEY');
  await page.locator('#api-key').fill(process.env.FLOWFORGE_API_KEY);
  await page.getByRole('button',{name:'Connect',exact:true}).click();
  await page.locator('#auth').waitFor({state:'hidden'});
  await page.getByRole('button',{name:'Submit job',exact:false}).first().click();
  await page.locator('#job-type').selectOption('demo-failure');
  await page.locator('#payload').fill('{"failUntilAttempt":1}');
  await page.locator('#idem').fill(require('node:crypto').randomUUID());
  await page.locator('#job-form').getByRole('button',{name:'Submit job',exact:true}).click();
  await page.locator('#job-dialog').waitFor({state:'hidden'});
  await page.locator('#recent').getByText('completed',{exact:true}).waitFor({timeout:45000});
  assert.equal(await page.locator('#recent').getByText('2/3',{exact:true}).count(),1);
  await page.locator('#recent tbody button').first().click();
  await page.locator('#detail').getByText('Attempt history').waitFor();
  await page.getByRole('button',{name:'Analyze failure',exact:true}).click();
  await page.locator('#analysis-result').waitFor();
  assert.match(await page.locator('#analysis-result').textContent(),/"category": "success"/);
  await page.getByRole('button',{name:'Workflows',exact:true}).click();
  await page.getByRole('button',{name:'Load example',exact:true}).click();
  await page.getByRole('button',{name:'Create workflow',exact:true}).click();
  await page.getByRole('button',{name:'Start run',exact:true}).click();
  await page.locator('#run-list').getByText('completed',{exact:true}).waitFor({timeout:60000});
  await page.getByRole('button',{name:'Overview',exact:true}).click();
  await page.mouse.move(1350,20);await page.screenshot({path:process.env.FLOWFORGE_SMOKE_SCREENSHOT || 'dashboard-smoke.png'});
  await page.setViewportSize({width:390,height:844});
  await page.waitForTimeout(300);
  const dimensions=await page.evaluate(()=>({width:window.innerWidth,scroll:document.documentElement.scrollWidth}));assert.ok(dimensions.scroll<=dimensions.width+1,JSON.stringify(dimensions));
  assert.deepEqual(errors,[]);
  console.log('PASS: authenticated dashboard, retry job with 2 attempts, AI analysis, DAG execution, responsive layout, no JS page exceptions');
 }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exit(1)});
