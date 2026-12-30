"""Generate the Batch 6 candidate without editing the 5.1 reactor or its test fixtures."""
from pathlib import Path
import re
import shutil

HERE = Path(__file__).resolve().parent
SOURCE = HERE.parent / 'org.egovframe.rte.bat.core/src/main/java'
OUTPUT = HERE / 'target/generated-sources/batch6'
CORE = 'org.springframework.batch.core.'
MOVED = {
    'Job': 'job.Job',
    'JobExecution': 'job.JobExecution',
    'UnexpectedJobExecutionException': 'job.UnexpectedJobExecutionException',
    'JobParameters': 'job.parameters.JobParameters',
    'InvalidJobParametersException': 'job.parameters.InvalidJobParametersException',
    'StepExecution': 'step.StepExecution',
    'StepContribution': 'step.StepContribution',
    'StepExecutionListener': 'listener.StepExecutionListener',
    'JobExecutionListener': 'listener.JobExecutionListener',
    'explore.JobExplorer': 'repository.explore.JobExplorer',
    'repository.JobExecutionAlreadyRunningException': 'launch.JobExecutionAlreadyRunningException',
    'repository.JobInstanceAlreadyCompleteException': 'launch.JobInstanceAlreadyCompleteException',
    'repository.JobRestartException': 'launch.JobRestartException',
}


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f'Expected exactly one Batch 5 expression: {old}')
    return text.replace(old, new)


def constructor(text, field, item, args):
    # Batch 6 validates required arguments inside the constructor.
    first = f'this.{field} = new {item}();'
    last = f'(({item}) this.{field}).afterPropertiesSet();'
    start = text.index(first)
    end = text.index(last, start) + len(last)
    indent = text[text.rindex('\n', 0, start) + 1:start]
    body = f'try {{\n{indent}    this.{field} = new {item}({args});'
    if field == 'writer':
        body += f'\n{indent}    {last}'
    return replace_once(text, text[start:end], body)


def migrate(path):
    text = path.read_text(encoding='utf-8')
    # Includes the class names in the XML produced by DefaultItemReader/Writer.
    text = re.sub(r'org\.springframework\.batch\.(item|repeat|support)\.',
                  r'org.springframework.batch.infrastructure.\1.', text)
    text = text.replace('JobParametersInvalidException', 'InvalidJobParametersException')
    text = re.sub(r'org\.springframework\.batch\.core\.([\w.]+)\b',
                  lambda match: CORE + MOVED.get(match[1], match[1]), text)
    text = text.replace('import org.springframework.batch.core.*;', '''import org.springframework.batch.core.*;
import org.springframework.batch.core.job.*;
import org.springframework.batch.core.job.parameters.*;
import org.springframework.batch.core.step.StepExecution;''')
    text = text.replace('extends JobExecutionListenerSupport', 'implements JobExecutionListener')
    text = text.replace('listener.JobExecutionListenerSupport;', 'listener.JobExecutionListener;')
    text = text.replace('extends ChunkListenerSupport', 'implements ChunkListener<Object, Object>')
    text = text.replace('listener.ChunkListenerSupport;', 'listener.ChunkListener;')
    if path.name in ('EgovChunkPreProcessor.java', 'EgovChunkPostProcessor.java'):
        method = 'beforeChunk' if 'Pre' in path.name else 'afterChunk'
        text = replace_once(text, f'{method}(ChunkContext context)', f'{method}(Chunk<Object> chunk)')
        text = text.replace('core.scope.context.ChunkContext', 'infrastructure.item.Chunk')
        text = text.replace('ChunkContext', 'Chunk')
    if path.name in ('EgovIndexFileReader.java', 'DefaultItemReader.java'):
        text = constructor(text, 'reader', 'FlatFileItemReader<T>', 'resource, lineMapper')
    if path.name == 'DefaultItemReader.java':
        text = constructor(text, 'reader', 'JdbcCursorItemReader', 'this.dataSource, this.sql, rowMapper')
        text = text.replace('import java.io.IOException;\n', '')
        start = text.index('} catch (IOException e)')
        end = text.index('} catch (Exception e)', start)
        text = replace_once(text, text[start:end], '')
    if path.name in ('EgovIndexFileWriter.java', 'DefaultItemWriter.java'):
        text = constructor(text, 'writer', 'FlatFileItemWriter<T>', '(WritableResource) this.resource, lineAggregator')
    if path.name == 'EgovSafeFlatFileItemWriter.java':
        text = replace_once(text, 'public EgovSafeFlatFileItemWriter() {',
                            '''public EgovSafeFlatFileItemWriter(LineAggregator<T> lineAggregator) {
        super(lineAggregator);
        this.sizeCheckAggregator = lineAggregator;''')
        text = text.replace('&lt;property name="lineAggregator"', '&lt;constructor-arg')
    if path.name == 'EgovBatchRunner.java':
        text = replace_once(text, 'jobParameters.getParameters().forEach((key, param) -> {',
                            'jobParameters.forEach(param -> {')
        text = replace_once(text, 'Object value = param.getValue();', 'Object value = param.value();')
        text = replace_once(text, 'properties.setProperty(key,', 'properties.setProperty(param.name(),')
    if path.name == 'EgovCommandLineRunner.java':
        text = replace_once(text, '''Map<String, JobParameter<?>> map = new HashMap<>(nextParameters.getParameters());
                map.putAll(jobParameters.getParameters());
                jobParameters = new JobParameters(map);''',
                            'jobParameters = new JobParametersBuilder(nextParameters).addJobParameters(jobParameters).toJobParameters();')
    return text


for source in SOURCE.rglob('*.java'):
    target = OUTPUT / source.relative_to(SOURCE)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(migrate(source), encoding='utf-8')

# The only shared Foundation class required by EgovBatchException.
base = Path('org/egovframe/rte/fdl/cmmn/exception/BaseRuntimeException.java')
(OUTPUT / base).parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(HERE.parent.parent / 'Foundation/org.egovframe.rte.fdl.cmmn/src/main/java' / base, OUTPUT / base)
